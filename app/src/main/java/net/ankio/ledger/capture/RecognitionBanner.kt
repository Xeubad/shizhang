package net.ankio.ledger.capture

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.FrameLayout
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.data.ChoiceIntent
import net.ankio.ledger.data.ChoiceOrigin
import net.ankio.ledger.data.findCategory
import net.ankio.ledger.data.displayLabel
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.data.paymentProvider
import net.ankio.ledger.data.AccountType
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ledger
import org.json.JSONObject

internal fun canChangeResultCategory(automatic:Boolean, direction:Direction?, current:Direction?=direction) =
    automatic && direction!=null && direction==current

/** Result feedback can open its saved bill; removed before every screenshot. */
class RecognitionBanner(private val service:Context) {
    private val handler=Handler(Looper.getMainLooper())
    private val windows=service.getSystemService(WindowManager::class.java)
    private var view:View?=null
    private var hide:Runnable?=null
    private val live=RecognitionLiveUpdate(service)
    private val picker=ResultPicker(service)
    private var resultIdentity:Pair<Long,String>?=null
    private var automaticResult=false
    private var resultDeadline=0L
    private val generation=java.util.concurrent.atomic.AtomicInteger()
    private var nativeDelivery=false
    private var pendingTiming:RecognitionTiming?=null
    private var cardView:ResultCardView?=null
    private var resultConfig=ResultPopupConfig.defaults()
    @Volatile private var lastWindowType=0
    @Volatile private var lastFailure=""
    @Volatile private var delivery="not_shown"
    internal val attached get()=view?.isAttachedToWindow==true
    fun diagnostics()=JSONObject().put("delivery",delivery).put("windowType",lastWindowType).put("lastFailure",lastFailure).put("attached",attached)
        .put("accountPanelOpen",picker.showing).put("categoryPanelOpen",cardView?.categoryPanelOpen==true).put("liveUpdate",live.diagnostics())
    fun show(message:String,loading:Boolean=false,onRepair:(()->Unit)?=null,recordId:Long?=null,automatic:Boolean=false) {
        showTimed(message,loading,onRepair,recordId,automatic,null)
    }

    internal fun showTimed(message:String,loading:Boolean,onRepair:(()->Unit)?,recordId:Long?,automatic:Boolean,timing:RecognitionTiming?,
        taskId:Long?=null,popupConfig:ResultPopupConfig?=null):(()->Unit)? {
        val token=generation.incrementAndGet()
        val progress=if(loading && taskId!=null)RecognitionProgress.Owner(taskId,token,generation) else null
        handler.post {
            if(generation.get()!=token) { timing?.stop();return@post }
            RecognitionProgress.display(progress)
            pendingTiming?.stop()
            pendingTiming=timing
            val wasNative=nativeDelivery
            // 相同触摸语义的提示直接换文案，结果卡和系统通知仍按各自生命周期交接。
            val reuseCapsule = !loading && !wasNative && (recordId==null || onRepair!=null) &&
                view is LinearLayout && attached && view?.isClickable==(onRepair!=null)
            if(!reuseCapsule)clearOverlay()
            val record=if(!loading && onRepair==null)recordId?.let {service.ledger.store.get(it)}?.takeIf {it.state==RecordState.POSTED} else null
            resultIdentity=record?.let {it.id to it.uid}
            // 系统通知转交到结果卡时仍保留任务来源；同为 OCR 的摇一摇不开放类别编辑。
            automaticResult=record!=null && automatic
            resultDeadline=0L
            val display=compactMessage(message)
            if(record!=null) {
                resultConfig=popupConfig ?: ResultPopupPreferences(service).load()
                live.cancel();nativeDelivery=false
                if(live.showResult("已记账 ¥ ${Money.display(record.bill.amountCents?:0)}","${record.bill.merchant} · ${service.ledger.store.categoryLabel(record.bill.direction, record.bill.category)}","已记账")) scheduleNativeResult(record,token)
                else showResult(record,token)
                logDelivery();return@post
            }
            // 错误、待确认等提示不代表已记账金额上屏。
            timing?.stop()
            if(onRepair==null && (loading || wasNative) && live.show(display,loading)) {
                nativeDelivery=true;delivery="live_update";lastFailure="";lastWindowType=0
                if(loading) {
                    // ColorOS and other system renderers may promote asynchronously.
                    // Keep the accepted quiet notification until completion or cancellation;
                    // absence of an immediate island never calls for a custom progress pill.
                    logDelivery()
                } else { hide=Runnable { if(generation.get()==token)removeNow() };handler.postDelayed(hide!!,live.feedbackDuration);logDelivery() }
            } else {
                live.cancel();nativeDelivery=false
                // Native progress is optional. Unsupported devices go straight to the
                // saved result card; a stale result identity cannot revive a success pill.
                if(loading || onRepair==null && recordId!=null) {
                    timing?.stop()
                    delivery="silent";lastFailure="";lastWindowType=0
                } else showCapsule(display,onRepair,token)
                logDelivery()
            }
        }
        if(progress==null)return null
        // 发布和撤回都在主线程执行。后到的撤回只能操作自己实际发布的那一代进度。
        return {
            handler.post {
                if(RecognitionProgress.withdraw(progress)) {
                    live.cancelProgress()
                    if(generation.get()==token) {
                        nativeDelivery=false
                        delivery="not_shown"
                    }
                }
            }
        }
    }
    private fun logDelivery() { service.ledger.executionLog.event("ocr","feedback",delivery,diagnostics()) }
    /** A single guarded automatic handoff; new feedback and screenshot cleanup cancel this runnable. */
    private fun scheduleNativeResult(record:LedgerRecord,token:Int) {
        pendingTiming?.enter(RecognitionTiming.Stage.NATIVE_ACCEPTED)
        hide?.let(handler::removeCallbacks)
        nativeDelivery=true;delivery="live_update";resultDeadline=SystemClock.elapsedRealtime()+6_000
        hide=object:Runnable {
            override fun run() {
                if(generation.get()==token && hide===this) {
                    val current=currentResult(record.id,record.uid)
                    live.cancel();nativeDelivery=false;hide=null
                    if(current==null)removeNow() else showResult(current,token)
                    logDelivery()
                }
            }
        }.also {handler.postDelayed(it,RecognitionLiveUpdate.RESULT_SUMMARY_DURATION)}
    }
    private fun currentResult(id:Long,uid:String):LedgerRecord? {
        if(resultIdentity!=(id to uid) || SystemClock.elapsedRealtime()>=resultDeadline)return null
        return service.ledger.store.get(id)?.takeIf {it.uid==uid && it.state==RecordState.POSTED}
    }
    private fun scheduleResultExpiry(token:Int,duration:Long) {
        hide?.let(handler::removeCallbacks)
        resultDeadline=SystemClock.elapsedRealtime()+duration
        hide=object:Runnable {
            override fun run() { if(generation.get()==token && hide===this)removeNow() }
        }.also {handler.postDelayed(it,duration)}
    }
    private fun pauseResultExpiry() {
        hide?.let(handler::removeCallbacks);hide=null;resultDeadline=Long.MAX_VALUE
    }
    private fun dismissResultAction() {
        if(cardView?.closeCategories()==true)return
        if(picker.showing)picker.close() else removeNow()
    }
    private fun showResult(record:LedgerRecord,token:Int) {
        if(generation.get()!=token || view!=null)return
        val colors=ResultColors(service)
        val metrics=windows.currentWindowMetrics
        val bounds=Rect(metrics.bounds)
        val insetTypes=WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        val insets=metrics.windowInsets.getInsetsIgnoringVisibility(insetTypes)
        val configuration=Configuration(service.resources.configuration)
        val safeWidth=(bounds.width()-insets.left-insets.right).coerceAtLeast(1)
        val availableHeight=(bounds.height()-insets.top-insets.bottom).coerceAtLeast(1)
        val gap=resultVerticalGap(availableHeight,colors.dp(180),colors.dp(32))
        val safeHeight=availableHeight-gap
        val offsetY=gap/8
        val card=resultBar(record,token)
        card.applyStyle(resultConfig.selected,resultConfig.style(),safeWidth,safeHeight)
        val width=card.cardWidthPx
        val side=minOf(colors.dp(16),(safeWidth-width)/2)
        val root=object:FrameLayout(service) {
            private fun active()=generation.get()==token && view===this
            // 等窗口完成本次派发再清理。浮窗局部的 insets 与屏幕安全区坐标不同。
            private fun checkWindow(configurationChanged:Boolean=false) {
                this@RecognitionBanner.handler.post {
                    if(!active())return@post
                    val current=windows.currentWindowMetrics
                    if(configurationChanged || current.bounds!=bounds ||
                        current.windowInsets.getInsetsIgnoringVisibility(insetTypes)!=insets)removeNow()
                }
            }
            override fun onConfigurationChanged(newConfig:Configuration) {
                super.onConfigurationChanged(newConfig)
                checkWindow(newConfig.orientation!=configuration.orientation ||
                    newConfig.screenWidthDp!=configuration.screenWidthDp || newConfig.screenHeightDp!=configuration.screenHeightDp ||
                    newConfig.densityDpi!=configuration.densityDpi || newConfig.fontScale!=configuration.fontScale)
            }
            override fun onApplyWindowInsets(insets:WindowInsets):WindowInsets {
                checkWindow()
                return super.onApplyWindowInsets(insets)
            }
            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
                if(active()) {view=null;removeNow()}
            }
            override fun dispatchTouchEvent(event:MotionEvent):Boolean {
                if(!active())return false
                if(event.actionMasked==MotionEvent.ACTION_OUTSIDE) {
                    dismissResultAction()
                    return false
                }
                if(event.actionMasked==MotionEvent.ACTION_DOWN && SystemClock.elapsedRealtime()>=resultDeadline) {
                    removeNow()
                    return false
                }
                return super.dispatchTouchEvent(event)
            }
            override fun dispatchKeyEvent(event:KeyEvent):Boolean {
                if(!active())return false
                if(event.keyCode==KeyEvent.KEYCODE_BACK) {
                    if(event.action==KeyEvent.ACTION_UP && !event.isCanceled)dismissResultAction()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode=true
            setPadding(side,gap/2-offsetY,side,gap-gap/2)
            clipChildren=false;clipToPadding=false
            setOnClickListener { dismissResultAction() }
        }
        root.addView(card,FrameLayout.LayoutParams(width,-2).apply { gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL })
        val params=WindowManager.LayoutParams(width+2*side,-2,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            // Accessibility windows have different default inset fitting across Android versions.
            // Use screen coordinates and the current system inset once, rather than fitting twice.
            setFitInsetsTypes(0)
            gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x=(insets.left-insets.right)/2
            y=insets.top+offsetY
        }
        try {
            windows.addView(root,params);view=root;cardView=card;delivery="capsule";lastWindowType=params.type;lastFailure="";root.requestFocus()
            card.onExpiryChanged={ remaining ->
                if(generation.get()==token && cardView===card) {
                    if(remaining==null)pauseResultExpiry() else scheduleResultExpiry(token,remaining)
                }
            }
            card.reveal()
            observeFirstFrame(card,token)
        } catch(error:Exception) {
            if(cardView===card)clearOverlay() else card.dispose()
            pendingTiming?.stop()
            if(root.isAttachedToWindow)runCatching {windows.removeViewImmediate(root)}
            lastFailure=error.javaClass.simpleName;delivery="toast";lastWindowType=0
            android.widget.Toast.makeText(service,"已记账，请在账单中查看",android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private fun resultBar(record:LedgerRecord,token:Int):ResultCardView {
        val store=service.ledger.store
        val bill=record.bill
        val account=record.accountUid?.let { uid -> store.accounts().firstOrNull { it.uid==uid } }
        val categoryEditable=canChangeResultCategory(automaticResult,bill.direction)
        val categories = bill.direction?.let { store.tree(it, includeArchived = true) }.orEmpty()
        val currentCategory = categories.findCategory(bill.category)
        lateinit var card:ResultCardView
        fun current()=generation.get()==token && cardView===card && attached
        card=ResultCardView(service,object:ResultCardActions {
            override fun onAccount(anchor:TextView) {
                if(!current() || cardView?.categoryPanelOpen==true)return
                if(picker.showing)picker.close()
                else showAccountPanel(record.id,record.uid)
            }

            override fun onCategory(anchor:TextView) {
                if(current() && categoryEditable)showCategoryPanel(record.id,record.uid,bill.direction)
            }

            override fun onReimbursement(checked:Boolean) {
                if(!current())return
                val latest=currentResult(record.id,record.uid)
                if(latest==null) { removeNow();return }
                val saved=runCatching { store.setRequiresReimbursement(record.id,record.uid,checked) }.isSuccess
                val value=if(saved)checked else latest.requiresReimbursement
                card.model?.let { card.bind(it.copy(reimbursement=value)) }
                card.showError(if(saved)null else "更改失败，请重试")
                if(saved)service.ledger.changed()
            }
        })
        val trusted=isTrustedMerchant(bill.merchant)
        val channel=when(record.userProvider ?: paymentProvider(record.capture)) {
            "wechat" -> "微信支付"
            "alipay" -> "支付宝"
            else -> ""
        }
        val sign=if(bill.direction==Direction.EXPENSE) "− ¥ " else "+ ¥ "
        card.bind(ResultCardModel(
            signedAmount=sign+Money.display(bill.amountCents?:0),
            merchant=if(trusted)bill.merchant else "商户未识别",
            categoryLabel=currentCategory?.let { categories.displayLabel(it) } ?: store.categoryLabel(bill.direction,bill.category),
            categoryIcon=currentCategory?.icon,
            accountLabel=account?.name?:"未关联账户",
            accountIcon=account?.kind?:"custom",
            reimbursement=record.requiresReimbursement,
            categoryEditable=categoryEditable,
            accountEditable=true,
            reimbursementEditable=true,
            timeLabel=java.text.SimpleDateFormat("MM月dd日 HH:mm",java.util.Locale.CHINA).format(java.util.Date(bill.occurredAt)),
            channelLabel=channel,
        ))
        if(trusted)Thread {
            val bytes=store.merchantIcon(record.id) ?: return@Thread
            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=2 }) ?: return@Thread
            handler.post {
                if(current())card.model?.let { card.bind(it.copy(merchantIcon=bitmap)) }
            }
        }.start()
        return card
    }
    private fun showCategoryPanel(id: Long, uid: String, shownDirection: Direction?) {
        val record = currentResult(id, uid) ?: return
        if (!canChangeResultCategory(automaticResult, shownDirection, record.bill.direction)) {
            removeNow()
            return
        }
        val direction = record.bill.direction ?: return
        val card = cardView ?: return
        val token = generation.get()
        val store = service.ledger.store
        val nodes = store.tree(direction, includeArchived = false)
        if (picker.showing) picker.close()
        var pendingChoice: ChoiceIntent? = null
        card.showCategories(nodes, record.bill.category) { node ->
            if (generation.get() != token || cardView !== card || !attached) {
                return@showCategories "此账单提示已结束，请重新打开账单"
            }
            val latest = currentResult(id, uid)
            if (latest == null || !canChangeResultCategory(automaticResult, shownDirection, latest.bill.direction)) {
                removeNow()
                return@showCategories "此账单提示已结束，请重新打开账单"
            }
            val intent = pendingChoice?.takeIf { it.key == node.key } ?: ChoiceIntent(
                java.util.UUID.randomUUID().toString(), uid, record.revision, node.key, ChoiceOrigin.RESULT, true
            ).also { pendingChoice = it }
            if (runCatching { store.updateBillCategory(id, intent, categoryOnce = true) }.isFailure) {
                return@showCategories "更换失败，请重试"
            }
            card.model?.let { card.bind(it.copy(categoryLabel = nodes.displayLabel(node), categoryIcon = node.icon)) }
            service.ledger.changed()
            null
        }
    }

    fun showAccountPanel(id:Long,uid:String):Boolean {
        if(Looper.myLooper()!=Looper.getMainLooper() || !attached || picker.showing || cardView?.categoryPanelOpen==true)return false
        val record=currentResult(id,uid)?:return false
        val card=cardView?:return false
        val anchor=card.findViewWithTag<TextView>("result-account")?:return false
        if(!anchor.isShown || !anchor.isEnabled)return false
        val token=generation.get()
        val store=service.ledger.store
        val defaults=store.channelDefaultAccounts().values.toSet()+listOfNotNull(store.defaultAccount()?.uid)
        val allAccounts=store.accounts()
        val channelAccounts=allAccounts.filter { it.kind=="wechat" || it.kind=="alipay" }
        // 一般自动记账弹窗优先只展示微信/支付宝账户；若用户尚未添加渠道账户或当前账单已关联其他特定账户，则保留完整列表。
        val visibleAccounts=if(channelAccounts.isNotEmpty() && (record.accountUid==null || channelAccounts.any { it.uid==record.accountUid })) channelAccounts else allAccounts
        val accounts=visibleAccounts.sortedByDescending {it.uid in defaults}
        val options=accounts.map {account ->
            val balanceLabel=if(account.type==AccountType.LIABILITY)"待还" else "余额"
            ResultPicker.Option(account.uid,account.name,"$balanceLabel ¥${Money.display(account.amountCents)}",account.kind)
        }+ResultPicker.Option(null,"不关联账户","不调整账户余额","custom")
        val emptyHint=if(accounts.isEmpty())"还没有账户，可在拾账的资产页添加" else null
        val opened=picker.show(options,record.accountUid,card,anchor,emptyHint,choose={value ->
            if(generation.get()!=token || cardView!==card || !attached) "此账单提示已结束，请重新打开账单"
            else if(currentResult(id,uid)==null) {
                removeNow()
                "此账单提示已结束，请重新打开账单"
            } else {
                val saved=runCatching { store.setRecordAccount(id,uid,value) }.isSuccess
                if(saved) {
                    val account=store.accounts().firstOrNull {it.uid==value}
                    card.model?.let { card.bind(it.copy(
                        accountLabel=account?.name?:"未关联账户",accountIcon=account?.kind?:"custom")) }
                    service.ledger.changed()
                }
                val problem=if(saved)null else "更换失败，请重试"
                card.showError(problem)
                problem
            }
        },closed={})
        if(opened)card.showError(null)
        return opened
    }
    // 通知提交和透明的动画起始帧均不能证明结果卡已绘制。只认当前反馈的首个非透明帧。
    private fun observeFirstFrame(target:View,token:Int) {
        val timing=pendingTiming ?: return
        fun current()=generation.get()==token && (view===target || cardView===target) && target.isShown && target.alpha>0f
        target.viewTreeObserver.addOnPreDrawListener(object:ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw():Boolean {
                if(generation.get()==token && (view===target || cardView===target) && !current())return true
                target.viewTreeObserver.removeOnPreDrawListener(this)
                if(!current())return true
                val drawn=Runnable { if(current())timing.visible() }
                if(target.isHardwareAccelerated)target.viewTreeObserver.registerFrameCommitCallback(drawn)
                else timing.stop() // 软件渲染无法确认帧提交，不推算可见耗时。
                return true
            }
        })
    }
    private fun reveal(target:View, fresh:Boolean) {
        target.animate().cancel()
        if(!ValueAnimator.areAnimatorsEnabled()) {
            target.alpha=1f
            return
        }
        if(fresh)target.alpha=0f
        if(target.alpha<1f)target.animate().alpha(1f).setDuration(150).start()
    }
    /** Actionable errors and permission guidance only; never an ordinary progress/success carrier. */
    private fun showCapsule(display:String,onRepair:(()->Unit)?,token:Int) {
        hide?.let(handler::removeCallbacks)
        val existing=view as? LinearLayout
        val colors=ResultColors(service)
        fun dp(n:Int)=colors.dp(n)
        val row=existing ?: LinearLayout(service).apply {
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(18),dp(12),dp(18),dp(12))
            background=colors.background(colors.surface,28)
            elevation=dp(18).toFloat()
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
            if(onRepair!=null)minimumHeight=dp(48)
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(colors.text(display,14).apply {
                setSingleLine(true)
                ellipsize=TextUtils.TruncateAt.END
                maxWidth=service.resources.displayMetrics.widthPixels-dp(104)
            },LinearLayout.LayoutParams(-2,-2))
        }
        if(onRepair!=null) {
            row.contentDescription="$display，点击补齐设置"
            row.setOnClickListener {
                if(generation.get()==token && view===row) {
                    removeNow()
                    onRepair()
                }
            }
        }
        if(existing!=null) {
            (row.getChildAt(0) as TextView).text=display
        } else {
            val params=WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or if(onRepair==null)WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0,
                android.graphics.PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL;y=dp(16) }
            try {
                windows.addView(row,params)
                view=row
                lastWindowType=params.type
            } catch(error:Exception) {
                lastFailure=error.javaClass.simpleName
                lastWindowType=0
                pendingTiming?.stop()
                if(row.isAttachedToWindow)runCatching { windows.removeViewImmediate(row) }
                delivery="toast"
                android.widget.Toast.makeText(service,display,android.widget.Toast.LENGTH_LONG).show()
                return
            }
        }
        delivery="capsule"
        lastFailure=""
        reveal(row, fresh=existing==null)
        observeFirstFrame(row,token)
        hide=Runnable {
            if(generation.get()!=token || view!==row)return@Runnable
            if(!ValueAnimator.areAnimatorsEnabled()) {
                removeNow()
            } else {
                row.animate().alpha(0f).setDuration(120).withEndAction {
                    if(generation.get()==token && view===row)removeNow()
                }.start()
            }
        }
        handler.postDelayed(hide!!,3600)
    }
    private fun compactMessage(message:String):String=when {
        message.startsWith("已记账 ¥") -> message
        "全额退款" in message -> "已全额退款，不予记账"
        "这是退款记录" in message || message==net.ankio.ledger.core.StandaloneRefundReceipt.MESSAGE -> "退款记录，不予记账"
        "无法确认账单窗口" in message -> "请收起浮层后重试"
        "页面正在切换" in message || "页面已经切换" in message -> "页面已切换，请重试"
        "不是已支持的应用" in message -> "请进入支持的账单页面"
        "截图" in message && ("无法" in message || "不能" in message) -> "当前页面无法截图"
        "无障碍" in message || "页面识别权限" in message -> DevicePermissionGuidance.current.permissionMessage
        "未识别到" in message -> "未识别到金额，请重试"
        "正在识别" in message -> "正在识别…"
        message.length<=20 -> message
        "识别失败" in message -> "识别失败，请重试"
        "权限" in message -> "权限不足，请检查设置"
        else -> message.replace("\n"," ").take(19)+"…"
    }
    private fun clearOverlay() {
        hide?.let(handler::removeCallbacks);hide=null
        picker.close(false)
        cardView?.dispose()
        // 清理时先解除视图身份，避免 detach 回调使新一轮反馈失效。
        val oldView=view
        view=null;cardView=null
        oldView?.let {it.animate().cancel();runCatching {windows.removeViewImmediate(it)}}
    }
    fun removeNow() { generation.incrementAndGet();RecognitionProgress.display(null);pendingTiming?.stop();pendingTiming=null;clearOverlay();live.cancel();nativeDelivery=false;resultIdentity=null;automaticResult=false;resultDeadline=0 }
    fun close() { val token=generation.incrementAndGet();handler.post { if(generation.get()==token)removeNow() } }
}
