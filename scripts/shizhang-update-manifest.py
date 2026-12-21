#!/usr/bin/env python3
"""核验 GitHub 正式资产并签发拾账 shizhang-stable 清单，支持离线预检与验签。"""
import argparse
import base64
import binascii
from contextlib import closing, contextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import resource
import ssl
import stat
import subprocess
import sys
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
PUBLIC_KEY = ROOT / 'app/src/main/res/raw/shizhang_update_public.der'
REPOSITORY = 'Xeubad/shizhang'
PACKAGE = 'asia.xeu.shizhang'
CHANNEL = 'shizhang-stable'
# 取自整包 SHA-256 已核对的公开正式 v2.0.0 APK，见 docs/updates.md。
PRODUCTION_APK_CERT_SHA256 = '039a20c3a707ee08811adabdf3ff989b25b681b1b0e54acee49b7f65f9788be1'
# 发布机的受控工具位置。生产入口不采用调用方的 SDK、JDK 或 OpenSSL 配置。
PRODUCTION_BUILD_TOOLS = Path('/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0')
PRODUCTION_JAVA = Path('/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java')
PRODUCTION_OPENSSL = Path('/opt/homebrew/opt/openssl@3/bin/openssl')
GITHUB_HOST = 'github.com'
GITHUB_ORIGIN = f'https://{GITHUB_HOST}'
GITHUB_APK_HOSTS = {'release-assets.githubusercontent.com', 'objects.githubusercontent.com'}
GITHUB_CA_FILE = '/etc/ssl/cert.pem'
ENVELOPE_LIMIT = 16 * 1024
PAYLOAD_LIMIT = 8192
APK_LIMIT = 128 * 1024 * 1024
NOTES_LIMIT = 2000
DECIMAL = re.compile(r'[1-9][0-9]{0,18}')
VERSION = re.compile(r'[0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?(?:-[0-9A-Za-z.-]+)?')
ASSET = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.apk')
ASSET_PATH = re.compile(r'/github-production-release-asset(?:-[0-9a-f]+)?/[0-9]+/[A-Za-z0-9._~-]+')
# 302 的临时查询串只做 URI 语法检查，从不写入清单。
URI_QUERY = re.compile(r"(?:[A-Za-z0-9._~!$&'()*+,;=:@/?-]|%[0-9A-Fa-f]{2})*")
REPO = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+')
SHA256 = re.compile(r'[0-9a-f]{64}')
UTC_SECONDS = re.compile(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z')
INT_FIELDS = {'schemaVersion', 'sequence', 'versionCode', 'sizeBytes'}
STRING_FIELDS = {'channel', 'packageName', 'versionName', 'tag', 'assetUrl', 'assetPath', 'releaseNotes',
                 'sha256', 'expiresAt'}
SPKI_P256 = bytes.fromhex('3059301306072a8648ce3d020106082a8648ce3d03010703420004')


class ManifestError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise ManifestError(message)


def trusted_file(path):
    path = Path(path)
    require(path.is_absolute(), '工具路径必须为绝对路径')
    resolved = path.resolve(strict=True)
    info = resolved.stat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid in (0, os.getuid()) and not info.st_mode & 0o022,
            '工具文件必须属于本机用户或 root，且其他用户不可写')
    return resolved


def run_tool(executable, args, payload=None, *, pass_fds=(), timeout=60):
    # 使用固定工作目录与环境，避免载入调用者的 OpenSSL 配置、Java 选项或动态库。
    env = {'PATH': '/usr/bin:/bin', 'LANG': 'C', 'LC_ALL': 'C', 'OPENSSL_CONF': '/dev/null', 'RANDFILE': '/dev/null'}
    options = {'input': payload} if payload is not None else {'stdin': subprocess.DEVNULL}
    try:
        result = subprocess.run([str(executable), *map(str, args)], **options, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, cwd='/', env=env, pass_fds=pass_fds, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        raise ManifestError(f'{Path(executable).name} 无法运行或超时') from None
    require(result.returncode == 0, f'{Path(executable).name} 校验或操作失败（退出码 {result.returncode}）')
    return result.stdout


@contextmanager
def pipe_bytes(data):
    # 仅承载数百字节的公钥、签名或口令。文件描述符只传给本次子进程。
    require(0 < len(data) <= 512, '管道参数长度无效')
    read_fd, write_fd = os.pipe()
    try:
        try:
            require(os.write(write_fd, data) == len(data), '管道写入不完整')
        finally:
            os.close(write_fd)
        yield read_fd
    finally:
        os.close(read_fd)


def fd_path(fd):
    return f'/dev/fd/{fd}'


@dataclass(frozen=True)
class OpenSSL:
    path: Path

    @classmethod
    def from_path(cls, path):
        return cls(trusted_file(path))

    def run(self, args, payload=None, *, pass_fds=()):
        return run_tool(self.path, args, payload, pass_fds=pass_fds)

    def verify(self, public_key, raw, signature):
        require(len(public_key) == 91 and public_key.startswith(SPKI_P256), '公钥须为 P-256 X.509 SPKI DER')
        require(valid_der_signature(signature), 'ECDSA DER 签名格式无效')
        with pipe_bytes(public_key) as public_fd, pipe_bytes(signature) as signature_fd:
            self.run(['dgst', '-sha256', '-keyform', 'DER', '-verify', fd_path(public_fd),
                      '-signature', fd_path(signature_fd)], raw, pass_fds=(public_fd, signature_fd))


def valid_der_signature(signature):
    if not 8 <= len(signature) <= 72 or signature[:2] != bytes([0x30, len(signature) - 2]):
        return False
    offset = 2
    for _ in range(2):
        if offset + 2 >= len(signature) or signature[offset] != 2:
            return False
        length = signature[offset + 1]
        offset += 2
        value = signature[offset:offset + length]
        if not 1 <= length <= 33 or len(value) != length or value[0] >= 128:
            return False
        if length > 1 and value[0] == 0 and value[1] < 128:
            return False
        offset += length
    return offset == len(signature)


def unique_object(pairs):
    value = {}
    for name, item in pairs:
        require(name not in value, 'JSON 含重复字段')
        value[name] = item
    return value


def forbid_number(_):
    raise ManifestError('JSON 数字格式无效')


def positive_text(value):
    require(DECIMAL.fullmatch(value) and int(value) <= 2**63 - 1, '整数超出约定范围')
    return int(value)


def read_json(blob, limit, fields):
    require(0 < len(blob) <= limit, 'JSON 文件大小超出约定')
    try:
        result = json.loads(blob.decode('utf-8'), object_pairs_hook=unique_object, parse_int=positive_text,
                            parse_float=forbid_number, parse_constant=forbid_number)
    except (UnicodeError, ValueError, RecursionError):
        raise ManifestError('JSON 须为无 BOM 的合法 UTF-8 对象') from None
    require(type(result) is dict and result.keys() == fields, 'JSON 字段与契约不符')
    return result


def from_base64(encoded):
    require(type(encoded) is str, 'Base64 字段类型错误')
    try:
        value = base64.b64decode(encoded, validate=True)
    except (ValueError, binascii.Error):
        raise ManifestError('Base64 格式无效') from None
    require(base64.b64encode(value).decode('ascii') == encoded, 'Base64 须有规范填充')
    return value


def pack_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8') + b'\n'


def wrap(raw, signature):
    return pack_json({'payload': base64.b64encode(raw).decode('ascii'),
                      'signature': base64.b64encode(signature).decode('ascii')})


def valid_asset_path(path):
    return ASSET_PATH.fullmatch(path) is not None and path.rsplit('/', 1)[-1] not in {'.', '..'}


def validate_release_notes(notes):
    require(type(notes) is str and notes.strip(), 'releaseNotes 须包含非空白纯文本')
    require(all(character in '\t\n\r' or 0x20 <= ord(character) < 0x7f or ord(character) > 0x9f
                for character in notes), 'releaseNotes 含无效控制字符')
    try:
        units = len(notes.encode('utf-16-le')) // 2
    except UnicodeError:
        raise ManifestError('releaseNotes 含无效 Unicode 字符') from None
    require(units <= NOTES_LIMIT, 'releaseNotes 不得超过 2000 个 UTF-16 代码单元')


def release_url_prefix(repository, tag):
    return f'{GITHUB_ORIGIN}/{repository}/releases/download/{tag}/'


def resolve_github_asset_path(url):
    prefix = f'{GITHUB_ORIGIN}/{REPOSITORY}/releases/download/v'
    remainder = url[len(prefix):] if url.startswith(prefix) else ''
    version, _, filename = remainder.partition('/')
    require(VERSION.fullmatch(version) and ASSET.fullmatch(filename), '仅可探测正式仓库的固定版本 APK')
    try:
        # 直连固定主机，不读取系统代理、客户端凭证或 TLS 会话密钥日志配置。
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.load_verify_locations(cafile=GITHUB_CA_FILE)
        with closing(http.client.HTTPSConnection(GITHUB_HOST, timeout=10, context=context)) as connection:
            connection.request('GET', url[len(GITHUB_ORIGIN):], headers={'User-Agent': 'Shizhang-Update-Signer/1'})
            with closing(connection.getresponse()) as response:
                require(response.status == 302, f'固定版本 APK 须已公开并由 GitHub 返回 HTTP 302（收到 {response.status}）')
                locations = response.headers.get_all('Location') or []
    except (OSError, http.client.HTTPException):
        raise ManifestError('无法通过 HTTPS 从 GitHub 核验固定版本 APK 跳转') from None
    require(len(locations) == 1, 'GitHub 跳转须有唯一的 Location')
    location = locations[0]
    require(location.startswith('https://') and re.fullmatch(r'[\x21-\x7e]+', location) and '#' not in location,
            'GitHub 跳转地址格式无效')
    try:
        target = urlsplit(location)
    except ValueError:
        raise ManifestError('GitHub 跳转地址格式无效') from None
    require(target.netloc in GITHUB_APK_HOSTS and URI_QUERY.fullmatch(target.query), 'GitHub 跳转未指向允许的官方 CDN')
    require(valid_asset_path(target.path), 'GitHub 跳转的原始 CDN 对象路径无效')
    return target.path


def validate_payload(fields, repository, channel=CHANNEL):
    require(REPO.fullmatch(repository), '发行仓库格式无效')
    for name in INT_FIELDS:
        require(type(fields[name]) is int and 0 < fields[name] < 2**63, f'{name} 须为正整数')
    for name in STRING_FIELDS.intersection(fields):
        require(type(fields[name]) is str, f'{name} 须为字符串')
    require(fields['schemaVersion'] == 1 and fields['channel'] == channel and fields['packageName'] == PACKAGE,
            '清单 schema、渠道或包名不匹配')
    version = fields['versionName']
    tag = fields['tag']
    require(VERSION.fullmatch(version) and tag == f'v{version}', '版本名与固定标签不匹配')
    prefix = release_url_prefix(repository, tag)
    url = fields['assetUrl']
    require(url.startswith(prefix) and ASSET.fullmatch(url[len(prefix):]), 'APK 地址须匹配仓库、标签及安全文件名')
    if 'assetPath' in fields:
        require(valid_asset_path(fields['assetPath']), 'assetPath 须为官方 CDN 原始对象路径')
    validate_release_notes(fields['releaseNotes'])
    require(fields['sizeBytes'] <= APK_LIMIT and SHA256.fullmatch(fields['sha256']), 'APK 大小或 SHA-256 无效')
    expiry = fields['expiresAt']
    require(UTC_SECONDS.fullmatch(expiry), '有效期须为 UTC RFC 3339 秒精度')
    try:
        expires_at = datetime.fromisoformat(expiry[:-1] + '+00:00')
    except ValueError:
        raise ManifestError('有效期日期无效') from None
    # java.time.Instant 会把 24:00 或闰秒归一化，原生要求原字符串一致。
    require(expires_at.isoformat().replace('+00:00', 'Z') == expiry, '有效期日期无效')
    return expires_at


def parse_payload(raw, repository, channel=CHANNEL):
    fields = read_json(raw, PAYLOAD_LIMIT, INT_FIELDS | STRING_FIELDS)
    return fields, validate_payload(fields, repository, channel)


@dataclass(frozen=True)
class Verified:
    fields: dict
    raw: bytes
    digest: str

    def accept_after(self, previous):
        if previous is not None:
            current = self.fields
            before = previous.fields
            require(current['versionCode'] >= before['versionCode'] and current['sequence'] >= before['sequence'],
                    '版本码或发布序号回退')
            require(current['sequence'] != before['sequence'] or self.digest == previous.digest, '同序号的载荷不同')
        return self


def verify(envelope, public_key, crypto, repository, now, channel=CHANNEL):
    fields = read_json(envelope, ENVELOPE_LIMIT, {'payload', 'signature'})
    raw = from_base64(fields['payload'])
    signature = from_base64(fields['signature'])
    require(0 < len(raw) <= PAYLOAD_LIMIT, '载荷超出大小限制')
    crypto.verify(public_key, raw, signature)
    fields, expires_at = parse_payload(raw, repository, channel)
    require(now is None or now < expires_at, '清单已过期')
    return Verified(fields, raw, hashlib.sha256(raw).hexdigest())


def check_release(fields, previous):
    if previous is None:
        return
    before = previous.fields
    require(fields['sequence'] > before['sequence'], '新签发清单必须提高发布序号')
    require(fields['versionCode'] >= before['versionCode'], '新签发清单不能降低版本码')
    if fields['versionCode'] == before['versionCode']:
        unchanged = ('versionName', 'tag', 'assetUrl', 'sizeBytes', 'sha256')
        if 'assetPath' in fields:
            unchanged += ('assetPath',)
        require(all(fields[name] == before[name] for name in unchanged), '同版本续期必须使用原 APK 和原固定资产')
        require(fields['expiresAt'] > before['expiresAt'], '同版本续期必须延长有效期')
    else:
        require(fields['tag'] != before['tag'], '新版本必须使用独立固定标签')


@dataclass(frozen=True)
class AndroidTools:
    aapt: Path
    java: Path
    apksigner_jar: Path

    @classmethod
    def from_paths(cls, sdk, java):
        sdk = Path(sdk)
        return cls(trusted_file(sdk / 'aapt'), trusted_file(java), trusted_file(sdk / 'lib/apksigner.jar'))

    @classmethod
    def production(cls):
        return cls.from_paths(PRODUCTION_BUILD_TOOLS, PRODUCTION_JAVA)

    def badging(self, apk_fd):
        return run_tool(self.aapt, ['dump', 'badging', fd_path(apk_fd)],
                        pass_fds=(apk_fd,)).decode('utf-8', errors='replace')

    def manifest_tree(self, apk_fd):
        return run_tool(self.aapt, ['dump', 'xmltree', fd_path(apk_fd), 'AndroidManifest.xml'],
                        pass_fds=(apk_fd,)).decode('utf-8', errors='replace')

    def certificate(self, apk_fd):
        # 用绝对路径直接执行 SDK jar，避免 SDK wrapper 通过 PATH 寻找 Java。
        report = run_tool(self.java, ['-Xmx512m', '-jar', self.apksigner_jar, 'verify', '--verbose', '--print-certs',
                                      fd_path(apk_fd)], pass_fds=(apk_fd,))
        report = report.decode('utf-8', errors='replace')
        signers = re.findall(r'^Number of signers: ([0-9]+)$', report, re.MULTILINE)
        certificates = re.findall(r'^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})$', report, re.MULTILINE)
        require(signers == ['1'] and len(certificates) == 1, 'APK 必须有且仅有一个通过验证的正式签名证书')
        return certificates[0]


@dataclass(frozen=True)
class ApkIdentity:
    size: int
    sha256: str


def file_stamp(info):
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def inspect_apk(apk, version, version_code, expected_certificate, tools, *, expected_sha256=None):
    require(VERSION.fullmatch(version) and type(version_code) is int and 0 < version_code < 2**63,
            '预期 APK 版本无效')
    require(SHA256.fullmatch(expected_certificate), '预期正式 APK 证书指纹须为小写 SHA-256')
    path = Path(apk).absolute()
    require(ASSET.fullmatch(path.name), 'APK 文件名不符合渠道契约')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as handle:
        original = os.fstat(fd)
        require(stat.S_ISREG(original.st_mode) and 0 < original.st_size <= APK_LIMIT, 'APK 须为符合大小上限的普通文件')
        # 核验和哈希共用同一个已打开的 APK，避免各工具按路径打开不同文件。
        digest = hashlib.sha256()
        size = 0
        for chunk in iter(lambda: handle.read(1024 * 1024), b''):
            size += len(chunk)
            require(size <= APK_LIMIT, 'APK 在读取中超过大小限制')
            digest.update(chunk)
        sha256 = digest.hexdigest()
        if expected_sha256 is not None:
            require(sha256 == expected_sha256, 'APK SHA-256 与已核实的发布产物不一致')
        handle.seek(0)
        require(tools.certificate(fd) == expected_certificate, 'APK 签名证书不匹配已核实的正式证书')
        handle.seek(0)
        badging = tools.badging(fd)
        identities = re.findall(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'(?: |$)",
                                badging, re.MULTILINE)
        require(identities == [(PACKAGE, str(version_code), version)], 'APK 包名或版本与正式发布目标不一致')
        handle.seek(0)
        tree = tools.manifest_tree(fd)
        require(not re.search(r'^application-debuggable\b', badging, re.MULTILINE), '拒绝可调试 APK')
        # aapt 将显式 false 输出为 (type 0x12)0x0，其他取值或资源引用一律拒绝。
        for line in tree.splitlines():
            flag = re.fullmatch(r'\s*A: android:(debuggable|testOnly)\(0x[0-9a-f]+\)=(.*)', line)
            if flag:
                require(flag[2] == '(type 0x12)0x0', '拒绝可调试或仅测试的 APK')
        require(size == original.st_size and file_stamp(os.fstat(fd)) == file_stamp(original)
                and file_stamp(path.lstat()) == file_stamp(original), 'APK 在核验过程中改变')
    return ApkIdentity(size, sha256)


def prepare_release(apk, version, version_code, certificate, expected_sha256, tools, sequence, expiry, previous,
                    repository, now, *, release_notes, resolve_asset_path=None, channel=CHANNEL):
    require(SHA256.fullmatch(expected_sha256), '预期正式 APK SHA-256 须为小写 SHA-256')
    validate_release_notes(release_notes)
    identity = inspect_apk(apk, version, version_code, certificate, tools, expected_sha256=expected_sha256)
    tag = f'v{version}'
    fields = {'schemaVersion': 1, 'channel': channel, 'packageName': PACKAGE, 'sequence': sequence,
              'versionCode': version_code, 'versionName': version, 'tag': tag,
              'assetUrl': release_url_prefix(repository, tag) + Path(apk).name,
              'releaseNotes': release_notes, 'sizeBytes': identity.size, 'sha256': identity.sha256, 'expiresAt': expiry}
    expires_at = validate_payload(fields, repository, channel)
    require(now < expires_at, '签发有效期必须晚于当前 UTC 时间')
    check_release(fields, previous)
    if resolve_asset_path is not None:
        fields['assetPath'] = resolve_asset_path(fields['assetUrl'])
    raw = pack_json(fields)
    require(len(raw) <= PAYLOAD_LIMIT, '载荷超出大小限制')
    if 'assetPath' in fields:
        parse_payload(raw, repository, channel)
        check_release(fields, previous)
    return raw


def prepare_production_release(apk, version, version_code, expected_sha256, sequence, expiry, previous, now, *,
                               release_notes, online=False):
    return prepare_release(apk, version, version_code, PRODUCTION_APK_CERT_SHA256, expected_sha256,
                           AndroidTools.production(), sequence, expiry, previous, REPOSITORY, now,
                           release_notes=release_notes, resolve_asset_path=resolve_github_asset_path if online else None)


def read_limit(path, limit):
    with Path(path).open('rb') as source:
        data = source.read(limit + 1)
    require(len(data) <= limit, '输入文件超过大小限制')
    return data


def create_exclusive(path, data, mode=0o644):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, mode)
    with os.fdopen(fd, 'wb') as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())


def main():
    # 此脚本既处理密钥口令也启动外部程序，禁止 core dump 继承给子进程。
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    verify_parser = commands.add_parser('verify', help='按仓库内嵌公钥验签', allow_abbrev=False)
    verify_parser.add_argument('manifest', type=Path)
    verify_parser.add_argument('--previous', type=Path)
    verify_parser.add_argument('--openssl', required=True, help='经确认的本机 OpenSSL 绝对路径')
    sign_parser = commands.add_parser('sign', help='核验本地 APK 和 GitHub 官方跳转后在本机签发', allow_abbrev=False)
    sign_parser.add_argument('--output', type=Path, required=True)
    dry_run_parser = commands.add_parser('dry-run', help='离线预检 APK 与清单字段', allow_abbrev=False)
    for command in (sign_parser, dry_run_parser):
        command.add_argument('--apk', type=Path, required=True)
        command.add_argument('--version-name', required=True)
        command.add_argument('--version-code', type=positive_text, required=True)
        command.add_argument('--apk-sha256', required=True, help='已核实的正式 APK SHA-256')
        command.add_argument('--sequence', type=positive_text, required=True)
        command.add_argument('--expires-at', required=True)
        command.add_argument('--release-notes-file', type=Path, required=True, help='UTF-8 纯文本发布说明')
        baseline = command.add_mutually_exclusive_group(required=True)
        baseline.add_argument('--previous', type=Path)
        baseline.add_argument('--first-release', action='store_true')
    try:
        args = parser.parse_args()
        now = datetime.now(timezone.utc)
        if args.command != 'verify':
            require(sys.flags.isolated, '生产签发与预检须使用 /usr/bin/python3 -IB')
        if args.command != 'dry-run' or args.previous is not None:
            openssl = args.openssl if args.command == 'verify' else PRODUCTION_OPENSSL
            crypto = OpenSSL.from_path(openssl)
            public = read_limit(PUBLIC_KEY, 512)
        previous = None
        if args.previous is not None:
            previous = verify(read_limit(args.previous, ENVELOPE_LIMIT), public, crypto, REPOSITORY, None)
        if args.command == 'verify':
            accepted = verify(read_limit(args.manifest, ENVELOPE_LIMIT), public, crypto, REPOSITORY, now)
        else:
            if args.command == 'sign':
                require(not os.path.lexists(args.output), '输出文件已经存在')
            try:
                notes = read_limit(args.release_notes_file, NOTES_LIMIT * 3).decode('utf-8')
            except UnicodeError:
                raise ManifestError('发布说明文件须为合法 UTF-8 文本') from None
            raw = prepare_production_release(args.apk, args.version_name, args.version_code, args.apk_sha256,
                                             args.sequence, args.expires_at, previous, now, release_notes=notes,
                                             online=args.command == 'sign')
            if args.command == 'dry-run':
                print('离线预检通过。assetPath 的来源待签发时通过 GitHub 核实。')
                print(json.dumps(json.loads(raw), ensure_ascii=False, indent=2))
                print(f'正式 APK 证书 SHA-256 {PRODUCTION_APK_CERT_SHA256}')
                return 0
            # -I 隔离运行时只允许从本脚本同目录加载密钥操作模块。
            import importlib.util
            spec = importlib.util.spec_from_file_location('shizhang_update_key', ROOT / 'scripts/shizhang_update_key.py')
            key = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(key)
            envelope = wrap(raw, key.sign_local(raw, public, crypto))
            accepted = verify(envelope, public, crypto, REPOSITORY, now)
            accepted.accept_after(previous)
            create_exclusive(args.output, envelope)
        accepted.accept_after(previous)
        print(json.dumps(accepted.fields, ensure_ascii=False, indent=2))
        print(f'载荷 SHA-256 {accepted.digest}')
    except (ManifestError, OSError) as problem:
        print(f'操作终止。{problem}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.modules['shizhang_update_manifest'] = sys.modules[__name__]
    sys.exit(main())
