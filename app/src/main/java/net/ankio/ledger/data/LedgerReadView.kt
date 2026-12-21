package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

/** Small read models: no OCR bodies or image blobs cross the bridge in a list request. */
class LedgerReadView(private val store:LedgerStore) {
    data class Window(val start:Long,val end:Long,val previous:Long)
    fun window(month:String):Window {
        require(Regex("(?:20[0-9]{2}|2100)-(?:0[1-9]|1[0-2])").matches(month))
        val c=Calendar.getInstance().apply { clear();set(month.take(4).toInt(),month.takeLast(2).toInt()-1,1) }
        val start=c.timeInMillis;c.add(Calendar.MONTH,1);val end=c.timeInMillis
        c.add(Calendar.MONTH,-2);return Window(start,end,c.timeInMillis)
    }
    /**
     * 只有整串都是金额时才返回条件：12 → 1200..1299 分（输整数通常想找「12 块多」那一档），
     * 12.5 → 精确 1250 分。带字母、负数、超过两位小数都交回文本匹配。
     */
    /**
     * 搜索框里的金额语法，和 web 侧 `amountMatches` 保持同一套规则：
     * `15` 命中 15.00–15.99 这一元区间，`15.5` 精确命中 15.50，`>15`/`<=15.5` 比较，
     * `10-20` / `10~20` 是闭区间，前面带 `-` 或 `−` 按绝对值处理（列表里的支出本来就是负号显示）。
     */
    private fun amountClause(value:String):Pair<String,List<String>>? {
        val raw=value.trim().replace("¥","").replace("￥","").replace(",","").replace("，","").replace(" ","").replace('−','-').replace('—','-')
        if(raw.isEmpty())return null
        fun exact(text:String):Long? {
            val m=AMOUNT_INPUT.matchEntire(text)?:return null
            val yuan=m.groupValues[1].toLongOrNull()?:return null
            val fraction=m.groupValues[2]
            return if(fraction.isEmpty())null else yuan*100+fraction.padEnd(2,'0').toLong()
        }
        fun yuan(text:String):Long? {
            val m=AMOUNT_INPUT.matchEntire(text)?:return null
            return if(m.groupValues[2].isEmpty())m.groupValues[1].toLongOrNull() else null
        }
        Regex("^(>=|<=|>|<|=)(.+)$").matchEntire(raw)?.let { cmp ->
            val op=cmp.groupValues[1]
            val body=cmp.groupValues[2].removePrefix("-")
            val fraction=exact(body)
            if(fraction!=null) return when(op) {
                ">="->"r.amount>=?" to listOf(fraction.toString()); ">"->"r.amount>?" to listOf(fraction.toString())
                "<="->"r.amount<=?" to listOf(fraction.toString()); "<"->"r.amount<?" to listOf(fraction.toString())
                else->"r.amount=?" to listOf(fraction.toString())
            }
            val unit=yuan(body)?:return null
            val base=unit*100
            return when(op) {
                ">="->"r.amount>=?" to listOf(base.toString())
                ">"->"r.amount>=?" to listOf((base+100).toString())
                "<="->"r.amount<?" to listOf((base+100).toString())
                "<"->"r.amount<?" to listOf(base.toString())
                else->"r.amount>=? AND r.amount<?" to listOf(base.toString(),(base+100).toString())
            }
        }
        Regex("^([0-9]{1,7}(?:\\.[0-9]{1,2})?)[-~至到]([0-9]{1,7}(?:\\.[0-9]{1,2})?)$").matchEntire(raw)?.let { range ->
            fun bound(text:String):Long {
                val fraction=exact(text)
                return fraction ?: (yuan(text)!!*100)
            }
            val low=bound(range.groupValues[1]);val high=bound(range.groupValues[2])
            val from=minOf(low,high);val to=maxOf(low,high)
            return "r.amount>=? AND r.amount<=?" to listOf(from.toString(),to.toString())
        }
        val body=raw.removePrefix("-")
        val match=AMOUNT_INPUT.matchEntire(body)?:return null
        val unit=match.groupValues[1].toLongOrNull()?:return null
        val fraction=match.groupValues[2]
        if(fraction.isEmpty()) {
            val base=unit*100
            return "r.amount>=? AND r.amount<?" to listOf(base.toString(),(base+100).toString())
        }
        return "r.amount=?" to listOf((unit*100+fraction.padEnd(2,'0').toLong()).toString())
    }

    private fun reimbursementWhere(value:String):String=when(value) {
        ""->"";"required"->" AND r.requires_reimbursement=1";"notRequired"->" AND r.requires_reimbursement=0"
        else->throw IllegalArgumentException("报销条件无效")
    }
    fun records(month:String,search:String="",offset:Int=0,limit:Int=200,direction:String="",category:String="",beforeAt:Long?=null,beforeId:Long?=null,tag:String="",reimbursement:String="",statistical:Boolean=false):JSONObject =
        readRecords(window(month), search, offset, limit, direction, category.takeIf { it.isNotBlank() }, beforeAt, beforeId, tag, reimbursement, statistical)

    fun statisticsRecords(from: String, through: String, direction: String, category: String?, beforeAt: Long?, beforeId: Long?, reimbursement: String): JSONObject =
        readRecords(statisticsWindow(from, through), "", 0, 200, direction, category, beforeAt, beforeId, "", reimbursement, true)

    internal fun statisticsDimensionRecords(query: StatisticsReadQuery): JSONObject =
        statisticsSnapshot { db ->
            readRecords(statisticsWindow(query.from, query.through), "", 0, 200, query.direction, null,
                query.cursor?.occurredAt, query.cursor?.id, "", query.reimbursement, true, query.drill, db)
        }

    private fun statisticsWindow(from: String, through: String): Window =
        statisticsWindow(LocalDate.parse(from), LocalDate.parse(through))

    private fun statisticsWindow(first: LocalDate, last: LocalDate): Window {
        require(first >= LocalDate.of(1800, 1, 1) && last <= LocalDate.of(2100, 12, 31) && first <= last)
        val zone = ZoneId.systemDefault()
        // 界面包含结束日，查询用次日零点作为上界，避免跨夏令时漏单。
        return Window(first.atStartOfDay(zone).toInstant().toEpochMilli(), last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), 0)
    }

    private fun readRecords(w: Window, search:String, offset:Int, limit:Int, direction:String, category:String?, beforeAt:Long?, beforeId:Long?, tag:String, reimbursement:String, statistical:Boolean,
        drill: StatisticsReadQuery.Drill? = null, db: SQLiteDatabase = store.readableDatabase):JSONObject {
        require(search.length<=200 && offset in 0..1_000_000 && limit in 1..200)
        require((beforeAt==null)==(beforeId==null))
        if(beforeAt!=null)require(beforeId!!>0 && offset==0 && (statistical || beforeAt>0))
        require(direction.isEmpty()||direction in Direction.entries.map { it.name })
        if(tag.isNotEmpty())BillTags.validate(listOf(tag))
        val where=StringBuilder("NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)")
        val args=mutableListOf<String>()
        if (statistical) where.append(" AND ${statisticalPredicate(ReimbursementStore.statisticalAmountSql())}")
        where.append(reimbursementWhere(reimbursement))
        if(search.isBlank()) { where.append(" AND r.occurred_at>=? AND r.occurred_at<?");args+=w.start.toString();args+=w.end.toString() }
        else {
            // 新旧名称都可搜到；命中一级改名时包含其下的二级账单。
            val renamed = "EXISTS (SELECT 1 FROM category_names n WHERE n.direction=r.direction AND ${CategoryCatalog.directMatchesSql("n.path")} AND n.name LIKE ? ESCAPE '\\')"
            val text="r.merchant LIKE ? ESCAPE '\\' OR r.category LIKE ? ESCAPE '\\' OR $renamed OR r.note LIKE ? ESCAPE '\\' OR r.transaction_id LIKE ? ESCAPE '\\' OR CASE r.source WHEN 'OCR' THEN '摇一摇' WHEN 'IMAGE' THEN '图片导入' WHEN 'MANUAL' THEN '手动' WHEN 'SMS' THEN '自动 · 短信' WHEN 'NOTIFICATION' THEN '自动 · 通知' END LIKE ? ESCAPE '\\'"
            // 整串是数字时同时按金额匹配，并与关键字取并集：输「40」既命中备注里的 40，
            // 也命中 40 元档（4000..4099 分）与 40.50 元。
            val amount=amountClause(search)
            if(amount==null) where.append(" AND ($text)") else { where.append(" AND ((${amount.first}) OR ($text))");args+=amount.second }
            val term="%"+search.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";repeat(6){args+=term}
        }
        if(direction.isNotBlank()) { where.append(if(direction=="EXPENSE")" AND (r.direction=? OR r.direction IS NULL)" else " AND r.direction=?");args+=direction }
        if(tag.isNotEmpty()) { where.append(" AND r.state='POSTED' AND instr(r.tags,?)>0");args+=BillTags.toStorage(listOf(tag)) }
        // null 表示不按分类筛选；传一级时同时包含它的二级，传“一级/二级”时精确命中。
        if(category!=null) {
            where.append(" AND ${CategoryCatalog.directMatchesSql()} AND r.state='POSTED'")
            args+=CategoryCatalog.directMatchArgs(category)
        }

        var dimensionJoin = ""
        if (drill != null) {
            when (drill.type) {
                "categoryTree" -> {
                    where.append(" AND ${CategoryCatalog.statisticsGroupMatchesSql()}")
                    args += CategoryCatalog.directMatchArgs(drill.key)
                    args += drill.key
                }
                "categoryExact" -> {
                    where.append(" AND r.category=?")
                    args += drill.key
                }
                "categorySmall" -> {
                    val small = requireNotNull(drill.smallExpense)
                    where.append(" AND r.category=? AND ${smallExpensePredicate(ReimbursementStore.statisticalAmountSql())}")
                    args += small.category
                    args += small.thresholdCents.toString()
                }
                else -> {
                    val dimension = StatisticsDimensions.all(ReimbursementStore.statisticalAmountSql()).first { it.type == drill.type }
                    dimensionJoin = dimension.join
                    where.append(" AND (${dimension.keySql})=?")
                    args += drill.key
                }
            }
        }

        if(beforeAt!=null) {
            where.append(" AND (r.occurred_at<? OR (r.occurred_at=? AND r.id<?))")
            args+=beforeAt.toString();args+=beforeAt.toString();args+=beforeId.toString()
        }
        val rows=JSONArray()
        db.rawQuery("""SELECT r.id,r.uid,r.merchant,r.category,r.note,r.amount,r.direction,r.occurred_at,r.state,r.source,
            r.reason,r.duplicate_id,r.refund_provider,r.refund_original,r.refund_amount,r.refund_mode,r.refund_id,
            i.merchant_key,length(a.image), (SELECT MAX(sequence) FROM capture_history h WHERE h.record_id=r.id),r.transaction_id,
            CASE WHEN lower(r.origin) LIKE '%com.tencent.mm%' OR r.origin IN ('微信','微信支付') THEN 'wechat'
                WHEN lower(r.origin) LIKE '%com.eg.android.alipaygphone%' OR r.origin='支付宝' THEN 'alipay'
                WHEN r.source IN ('IMAGE','OCR') AND instr(r.raw_text,'微信')>0 AND instr(r.raw_text,'支付宝')=0 THEN 'wechat'
                WHEN r.source IN ('IMAGE','OCR') AND instr(r.raw_text,'支付宝')>0 AND instr(r.raw_text,'微信')=0 THEN 'alipay' END,r.tags,r.requires_reimbursement,${ReimbursementStore.repaymentAmountSql()}
            FROM records r LEFT JOIN merchant_icons i ON i.record_id=r.id LEFT JOIN merchant_icon_assets a ON a.merchant_key=i.merchant_key$dimensionJoin
            WHERE $where ORDER BY r.occurred_at DESC,r.id DESC LIMIT ${limit+1} OFFSET $offset""",args.toTypedArray()).use { c ->
            while(c.moveToNext())rows.put(JSONObject().apply {
                put("id",c.getLong(0));put("uid",c.getString(1));put("merchant",c.getString(2));put("category",c.getString(3));put("note",c.getString(4))
                put("amountCents",if(c.isNull(5))JSONObject.NULL else c.getLong(5));put("direction",if(c.isNull(6))JSONObject.NULL else c.getString(6))
                put("occurredAt",c.getLong(7));put("state",c.getString(8));put("source",c.getString(9));put("reason",c.getString(10))
                put("duplicateId",if(c.isNull(11))JSONObject.NULL else c.getLong(11))
                put("refund",if(c.isNull(12))JSONObject.NULL else JSONObject().put("provider",c.getString(12)).put("originalAmountCents",c.getLong(13))
                    .put("refundedCents",c.getLong(14)).put("mode",c.getString(15)).put("refundId",if(c.isNull(16))JSONObject.NULL else c.getString(16)))
                put("hasMerchantIcon",!c.isNull(18));put("merchantIconKey",if(c.isNull(18))JSONObject.NULL else c.getString(17));put("merchantIconRevision",c.getInt(18))
                put("historyRevision",c.getInt(19).toString());put("hasScreenshot",false);put("captureMode","");put("iconStatus",if(!c.isNull(18))"cached" else "")
                put("transactionId",if(c.isNull(20))JSONObject.NULL else c.getString(20))
                put("paymentProvider",if(c.isNull(21))JSONObject.NULL else c.getString(21));put("tags",JSONArray(BillTags.fromStorage(c.getString(22))))
                put("requiresReimbursement",c.getInt(23)==1)
                put("reimbursementReceivedCents",c.getLong(24));put("isReimbursementRepayment",c.getLong(24)>0)
                put("statisticalAmountCents",if(c.isNull(5))JSONObject.NULL else c.getLong(5)-c.getLong(24))
            })
        }
        val more=rows.length()>limit;if(more)rows.remove(rows.length()-1)
        val last=rows.optJSONObject(rows.length()-1)
        return JSONObject().put("records",rows).put("hasMore",more).put("offset",offset).put("limit",limit)
            .put("nextCursor",if(more && last!=null)JSONObject().put("occurredAt",last.getLong("occurredAt")).put("id",last.getLong("id")) else JSONObject.NULL)
    }
    private fun statisticalPredicate(amount: String) =
        "r.state='POSTED' AND (r.direction='EXPENSE' OR (r.direction='INCOME' AND $amount>0))"

    private fun <T> statisticsSnapshot(read: (SQLiteDatabase) -> T): T = synchronized(store) {
        val db = store.readableDatabase
        db.beginTransactionNonExclusive()
        try {
            read(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    // rawQuery 的参数绑定为文本；净额是表达式，必须显式按整数而不是存储类型比较。
    private fun smallExpensePredicate(amount: String) =
        "r.direction='EXPENSE' AND $amount BETWEEN 1 AND CAST(? AS INTEGER)"

    internal fun lifestyleWindows(today: LocalDate, thresholdCents: Long, reimbursement: String): JSONObject {
        require(thresholdCents in SMALL_EXPENSE_CENTS)
        val filter = reimbursementWhere(reimbursement)
        val rolling = statisticsWindow(today.minusDays(29), today)
        val calendar = statisticsWindow(today.withDayOfMonth(1).minusMonths(3), today)
        val amount = ReimbursementStore.statisticalAmountSql()
        val scope = "r.state='POSTED' AND r.occurred_at>=? AND r.occurred_at<? " +
            "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"
        return statisticsSnapshot { db ->
            val latte = JSONArray()
            db.rawQuery(
                "SELECT r.category,SUM($amount),COUNT(*) FROM records r " +
                    "WHERE $scope$filter AND ${smallExpensePredicate(amount)} GROUP BY 1 ORDER BY 2 DESC,1",
                arrayOf(rolling.start.toString(), rolling.end.toString(), thresholdCents.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) latte.put(JSONObject().put("name", cursor.getString(0))
                    .put("amount", cursor.getLong(1)).put("count", cursor.getLong(2)))
            }
            // 月度基准不跟随统计页的报销筛选，也不限制单笔上限。
            val months = JSONArray()
            db.rawQuery(
                "SELECT substr(${StatisticsDimensions.DAY_SQL},1,7),r.category,SUM($amount),COUNT(*) FROM records r " +
                    "WHERE $scope AND r.direction='EXPENSE' AND $amount>0 GROUP BY 1,2 ORDER BY 1,2",
                arrayOf(calendar.start.toString(), calendar.end.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) months.put(JSONObject().put("month", cursor.getString(0))
                    .put("name", cursor.getString(1)).put("amount", cursor.getLong(2)).put("count", cursor.getLong(3)))
            }
            val accounts = JSONArray()
            for (account in store.accounts()) {
                accounts.put(JSONObject().put("uid", account.uid).put("name", account.name).put("type", account.type.name)
                    .put("amountCents", account.amountCents).put("includedInAssets", account.includedInAssets))
            }
            JSONObject().put("latte", latte).put("months", months).put("accounts", accounts)
        }
    }

    fun statistics(from: String, through: String, monthly: Boolean, reimbursement: String): JSONObject =
        statisticsSnapshot { db -> statistics(db, from, through, monthly, reimbursement) }

    private fun statistics(db: SQLiteDatabase, from: String, through: String, monthly: Boolean, reimbursement: String): JSONObject {
        val window = statisticsWindow(from, through)
        val amount = ReimbursementStore.statisticalAmountSql()
        val where = "${statisticalPredicate(amount)} AND r.occurred_at>=? AND r.occurred_at<? " +
            "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)${reimbursementWhere(reimbursement)}"
        val args = arrayOf(window.start.toString(), window.end.toString())
        val totals = JSONObject().put("income", 0).put("expense", 0).put("incomeCount", 0).put("expenseCount", 0)
        val subcategories = JSONArray()
        // direction to 一级 -> [金额, 笔数]；一级排行由完整分类聚合而来，保持同一统计口径。
        val parentTotals = LinkedHashMap<Pair<String, String>, LongArray>()

        db.rawQuery(
            "SELECT r.direction,r.category,SUM($amount),COUNT(*) FROM records r WHERE $where GROUP BY 1,2 ORDER BY 3 DESC,2", args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val direction = cursor.getString(0)
                val name = cursor.getString(1)

                val key = if (direction == "INCOME") "income" else "expense"
                val value = cursor.getLong(2)
                val count = cursor.getInt(3)
                totals.put(key, totals.getLong(key) + value).put(key + "Count", totals.getInt(key + "Count") + count)
                val parent = CategoryCatalog.parentOf(Direction.valueOf(direction), name) ?: name
                subcategories.put(JSONObject().put("direction", direction).put("name", name)
                    .put("parent", parent).put("amount", value).put("count", count))
                val agg = parentTotals.getOrPut(direction to parent) { LongArray(2) }
                agg[0] += value; agg[1] += count
            }
        }
        val categories = JSONArray()
        parentTotals.entries.sortedByDescending { it.value[0] }.forEach { (key, agg) ->
            categories.put(JSONObject().put("direction", key.first).put("name", key.second)
                .put("amount", agg[0]).put("count", agg[1].toInt()))
        }

        val dailyBuckets = JSONArray()
        val months = sortedMapOf<Pair<String, String>, LongArray>(compareBy({ it.first }, { it.second }))
        db.rawQuery(
            "SELECT ${StatisticsDimensions.DAY_SQL},r.direction,SUM($amount),COUNT(*) " +
                "FROM records r WHERE $where GROUP BY 1,2 ORDER BY 1,2", args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val day = cursor.getString(0)
                val direction = cursor.getString(1)
                val value = cursor.getLong(2)
                val count = cursor.getLong(3)
                dailyBuckets.put(statisticsBucket(day, direction, value, count))
                if (monthly) {
                    val aggregate = months.getOrPut(day.take(7) to direction) { LongArray(2) }
                    aggregate[0] += value
                    aggregate[1] += count
                }
            }
        }
        val buckets = if (!monthly) dailyBuckets else JSONArray().apply {
            months.forEach { (key, value) -> put(statisticsBucket(key.first, key.second, value[0], value[1])) }
        }
        // 单笔排行按净额倒序，与统计口径一致（含退款抵扣与报销到账）；两个方向各取 6 笔。
        val top = JSONArray()
        for (direction in listOf("EXPENSE", "INCOME")) {
            db.rawQuery(
                "SELECT r.id,r.merchant,r.category,r.note,$amount,r.occurred_at FROM records r " +
                    "WHERE $where AND r.direction=? ORDER BY 5 DESC,r.occurred_at DESC,r.id DESC LIMIT 6",
                args + direction,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    top.put(
                        JSONObject().put("id", cursor.getLong(0)).put("merchant", cursor.getString(1))
                            .put("category", cursor.getString(2)).put("note", cursor.getString(3))
                            .put("amount", cursor.getLong(4)).put("occurredAt", cursor.getLong(5))
                            .put("direction", direction),
                    )
                }
            }
        }
        val result = JSONObject().put("totals", totals).put("categories", categories).put("subcategories", subcategories)
            .put("buckets", buckets).put("dailyBuckets", dailyBuckets).put("top", top)
        for (dimension in StatisticsDimensions.all(amount)) {
            val groups = JSONArray()
            db.rawQuery(
                "SELECT r.direction,${dimension.keySql},MIN(${dimension.labelSql}),SUM($amount),COUNT(*) " +
                    "FROM records r${dimension.join} WHERE $where GROUP BY 1,2 ORDER BY 4 DESC,1,2", args,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val key = cursor.getString(1)
                    groups.put(statisticsBucket(key, cursor.getString(0), cursor.getLong(3), cursor.getLong(4))
                        .put("label", cursor.getString(2))
                        .put("drill", JSONObject().put("type", dimension.type).put("key", key)))
                }
            }
            result.put(dimension.field, groups)
        }
        return result
    }

    private fun statisticsBucket(key: String, direction: String, amount: Long, count: Long) =
        JSONObject().put("key", key).put("direction", direction).put("amount", amount).put("count", count)


    fun summary(month:String,reimbursement:String=""):JSONObject {
        val w=window(month);val result=JSONObject().put("month",month)
        val scope=reimbursementWhere(reimbursement)
        val amount=ReimbursementStore.statisticalAmountSql()
        val statisticalScope=" AND (r.direction!='INCOME' OR $amount>0)"
        fun totals(start:Long,end:Long):JSONObject {
            val total=JSONObject().put("expense",0).put("income",0).put("expenseCount",0).put("incomeCount",0)
            store.readableDatabase.rawQuery("SELECT direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY direction",arrayOf(start.toString(),end.toString())).use { c ->
                while(c.moveToNext()){val key=if(c.getString(0)=="INCOME")"income" else "expense";total.put(key,c.getLong(1));total.put(key+"Count",c.getInt(2))}
            };return total
        }
        result.put("totals",totals(w.start,w.end));result.put("previous",totals(w.previous,w.start))
        val subcategories=JSONArray();val parents=LinkedHashMap<Pair<String,String>,LongArray>()
        store.readableDatabase.rawQuery("SELECT direction,category,SUM($amount),COUNT(*) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY direction,category ORDER BY SUM($amount) DESC",arrayOf(w.start.toString(),w.end.toString())).use { c ->
            while(c.moveToNext()){
                val direction=c.getString(0);val name=c.getString(1);val value=c.getLong(2);val count=c.getInt(3)
                val parent=CategoryCatalog.parentOf(Direction.valueOf(direction), name) ?: name
                subcategories.put(JSONObject().put("direction",direction).put("name",name).put("parent",parent).put("amount",value).put("count",count))
                val agg=parents.getOrPut(direction to parent){LongArray(2)};agg[0]+=value;agg[1]+=count
            }
        }
        val categories=JSONArray();parents.entries.sortedByDescending{it.value[0]}.forEach { (key,agg)->
            categories.put(JSONObject().put("direction",key.first).put("name",key.second).put("amount",agg[0]).put("count",agg[1].toInt()))
        }
        result.put("categories",categories);result.put("subcategories",subcategories)
        val days=JSONArray();store.readableDatabase.rawQuery("SELECT strftime('%d',occurred_at/1000,'unixepoch','localtime'),direction,SUM($amount) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY 1,2 ORDER BY 1",arrayOf(w.start.toString(),w.end.toString())).use { c ->
            while(c.moveToNext())days.put(JSONObject().put("day",c.getString(0).toInt()).put("direction",c.getString(1)).put("amount",c.getLong(2)))
        };result.put("days",days)
        result.put("postedCount",store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records r WHERE state='POSTED' AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope",null).use { it.moveToFirst();it.getInt(0) })
        return result
    }
    private companion object {
        private val AMOUNT_INPUT=Regex("([0-9]{1,7})(?:\\.([0-9]{1,2}))?")
    }

}
