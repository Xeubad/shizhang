package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.ui.LedgerWebBridge
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real WebView/native consent boundary: merely opening a page must not authorize capture. */
@RunWith(AndroidJUnit4::class)
class PaymentSettingsUiTest {
    private val app get()=ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test fun settingsShowTwoIndependentAppsAndOrderedPreferenceEntries() {
        val selected=app.channels.selectedAutoPackages();val enabled=app.channels.automaticEnabled()
        try {
            app.channels.setAutomaticEnabled(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);web.ready();web.run("go('settings')")
                web.await("document.querySelectorAll('[data-payment-app]').length===2")
                // 逐项锁定基线入口：AI 中心为一级独立入口，其余分组入口按序排列。
                assertEquals("true", web.value("document.querySelector('#vision-ai-entry')?.classList.contains('settings-direct-entry')"))
                assertEquals("bill-report-entry,merchant-profiles-entry,category-management-entry,panel-library-entry,popup-editor-entry,privacy-lock-entry,backup,version-update-entry,privacy-banner,about-app", web.text("""
                    [...document.querySelectorAll('.account-preferences>button')]
                        .map(button => button.id || button.className).join(',')
                """.trimIndent()))
                assertEquals("true", web.value("!document.querySelector('#screenshot-storage, #automatic-toggle, #update-auto')"))
                assertEquals("0", web.value("document.querySelectorAll('#settings .settings-group-head small, #settings .entry-state').length"))
                web.await("[...document.querySelectorAll('[data-payment-app]')].every(e=>e.getAttribute('aria-checked')==='false') && document.querySelectorAll('#settings .steps .step').length===3")
                // The entry is inside a collapsed native details group; open it as a user would before interacting.
                web.run("document.querySelector('#category-management-entry').closest('details').open=true")
                web.await("document.querySelector('#category-management-entry').getClientRects().length>0")
                web.run("document.querySelector('#category-management-entry').click()")
                web.await("document.querySelector('#sheet').open && document.querySelector('#category-manager h2')?.textContent==='分类管理'")
                web.run("document.querySelector('#category-manager [data-kind=income]').click()")
                web.await("document.querySelector('#category-manager [data-kind=income]').getAttribute('aria-pressed')==='true'")
                web.run("closeSheet(false)")
                web.run("document.querySelector('#backup').click()")
                web.await("document.querySelector('#export-backup') && document.querySelector('#restore-backup')")
                web.run("closeSheet(false)")
                var updateEnabled = false
                scenario.onActivity { updateEnabled = it.forkUpdateOnline() && !it.forkUpdateIsQa() }
                if (updateEnabled) {
                    web.run("document.querySelector('#version-update-entry').closest('details').open=true")
                    web.await("document.querySelector('#version-update-entry').getClientRects().length>0")
                    assertEquals("false", web.value("document.querySelector('#version-update-entry').disabled"))
                    web.run("document.querySelector('#version-update-entry').click()")
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    instrumentation.waitForIdleSync()
                    val activeWindow = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
                    val updatePanelVisible = listOf("版本与更新", "正在检查更新").any { title ->
                        activeWindow.findAccessibilityNodeInfosByText(title).isNotEmpty()
                    }
                    assertTrue(updatePanelVisible)
                    web.run("document.querySelector('#version-update-entry').closest('details').open=false")
                } else {
                    assertEquals("true", web.value("document.querySelector('#version-update-entry').hidden"))
                }
                web.run("document.querySelector('#settings').scrollTop=0")
                web.await("document.querySelector('#settings').scrollTop===0")
                assertEquals(selected,app.channels.selectedAutoPackages());assertFalse(app.channels.automaticEnabled())
            }
        } finally { app.channels.setAutomaticEnabled(enabled);app.changed() }
    }

    @Test fun paymentDefaultCategoriesCanBeSetAndClearedIndependently() {
        val beforeWechat=app.channels.defaultCategory(PaymentApps.WECHAT)
        val beforeAlipay=app.channels.defaultCategory(PaymentApps.ALIPAY)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario)
                web.ready()
                web.run("go('settings')")

                fun selectCategory(packageName: String, category: String) {
                    val selector = """document.querySelector('[data-payment-default-category="$packageName"]')"""
                    web.await("""$selector?.getClientRects().length > 0 && $selector.querySelector('option[value="$category"]')""")
                    web.run("""
                        const select = $selector;
                        select.value = '$category';
                        select.dispatchEvent(new Event('change', {bubbles: true}));
                    """.trimIndent())
                }

                selectCategory(PaymentApps.WECHAT,"住宿")
                selectCategory(PaymentApps.ALIPAY,"购物")
                assertEquals("住宿",app.channels.defaultCategory(PaymentApps.WECHAT))
                assertEquals("购物",app.channels.defaultCategory(PaymentApps.ALIPAY))
                selectCategory(PaymentApps.WECHAT,"")
                assertNull(app.channels.defaultCategory(PaymentApps.WECHAT))
                assertEquals("购物",app.channels.defaultCategory(PaymentApps.ALIPAY))
            }
        } finally {
            app.channels.setDefaultCategory(PaymentApps.WECHAT,beforeWechat)
            app.channels.setDefaultCategory(PaymentApps.ALIPAY,beforeAlipay);app.changed()
        }
    }

    @Test fun cancelingIndividualAppSetupDoesNotSelectOrEnableApplications() {
        val target=PaymentApps.entries.firstOrNull { it.packageName in setOf(PaymentApps.WECHAT,PaymentApps.ALIPAY) && runCatching { app.packageManager.getApplicationInfo(it.packageName,0) }.isSuccess }
        org.junit.Assume.assumeNotNull(target)
        val selected=app.channels.selectedAutoPackages();val enabled=app.channels.automaticEnabled()
        try {
            app.channels.setAutomaticEnabled(false)
            PaymentApps.entries.forEach { app.channels.setAutoPackage(it.packageName,false) }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web=WebUiProbe(scenario);web.ready();web.run("go('settings');document.querySelector('[data-payment-app=\"${target!!.packageName}\"]').click()")
                web.await("document.querySelector('#detailDialog').open")
                assertTrue(app.channels.selectedAutoPackages().isEmpty());assertFalse(app.channels.automaticEnabled())
                web.run("document.querySelector('.sms-sheet-close').click()")
                web.await("!document.querySelector('#detailDialog').open")
                assertTrue(app.channels.selectedAutoPackages().isEmpty());assertFalse(app.channels.automaticEnabled())
            }
        } finally {
            app.recognitionSession.invalidate();PaymentApps.entries.forEach { app.channels.setAutoPackage(it.packageName,it.packageName in selected) }
            app.channels.setAutomaticEnabled(enabled);app.changed()
        }
    }

    @Test fun queuedAutomaticCaptureShowsLoadingAndKeepsTheEditorLocked() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready()
            try {
            web.run("refresh=()=>render();recognitionTasks=[{id:900000001,source:'OCR',origin:'payment_auto:com.tencent.mm',createdAt:Date.now(),status:'QUEUED',message:'已获取截图，等待识别',hasScreenshot:false}];render()")
            web.await("document.querySelector('[data-task=\"900000001\"]').classList.contains('is-recognizing') && document.querySelector('[data-task=\"900000001\"] .recognition-spinner') && document.querySelector('[data-task=\"900000001\"] .recognition-state').textContent==='处理中'")
            web.run("openTask(900000001)")
            web.await("document.querySelector('#record-panel').open && document.querySelector('#source-label').textContent==='交易自动识别' && document.querySelector('.scanning').textContent==='已获取截图，等待识别…' && document.querySelector('#import-form .primary').disabled && document.querySelector('#merchant').disabled && document.querySelector('#delete-record').hidden")
            } finally {web.run("recognitionTasks=[];working=false;closeRecordPanel(false);draft=null;render()")}
        }
    }

    @Test fun bridgeRejectsUnknownApplicationsAndInvalidRetentionWithoutMutatingSettings() {
        val selected=app.channels.selectedAutoPackages()
        val retention=app.screenshots.stats().getInt("retentionDays")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val bridge=LedgerWebBridge(activity)
                assertFalse(JSONObject(bridge.setAutoApplication("com.example.not-authorized",true)).getBoolean("ok"))
                assertFalse(JSONObject(bridge.setScreenshotRetention(-1)).getBoolean("ok"))
                assertFalse(JSONObject(bridge.setScreenshotRetention(365)).getBoolean("ok"))
                assertEquals(selected,app.channels.selectedAutoPackages())
                assertEquals(retention,app.screenshots.stats().getInt("retentionDays"))
            }
        }
    }
}
