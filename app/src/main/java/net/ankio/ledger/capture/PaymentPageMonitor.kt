package net.ankio.ledger.capture

import android.app.KeyguardManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.ankio.ledger.core.*
import net.ankio.ledger.ledger
import org.json.JSONObject

/** Automatic reads require a selected payment activity; explicit shakes preflight the user's current app. */
internal class PaymentPageMonitor(private val service:ScreenCaptureService,private val capture:(PaymentMatch, RecognitionTiming?)->Unit):AutoCloseable {
    private val probe=CaptureProbe()
    private val readLock=Mutex()
    private val activities=java.util.concurrent.ConcurrentHashMap<Int,String>()
    private val packages=java.util.concurrent.ConcurrentHashMap<Int,String>()
    private data class RecentActivity(val name:String,val at:Long)
    private val recentActivities=java.util.concurrent.ConcurrentHashMap<String,RecentActivity>()
    private val claims=PaymentGate()
    private val visits=PaymentVisits(service)
    private val rejectedEvents=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val retryCounts=java.util.concurrent.ConcurrentHashMap<String,Int>()
    private var check:Job?=null
    private val checks=Channel<RecognitionTiming.Trigger?>(Channel.CONFLATED)
    @Volatile private var checking=false
    @Volatile private var checkRequests=0L
    @Volatile private var checkPasses=0L
    private var lateWakeEventAt=-1L
    @Volatile private var lastEventAt=0L
    @Volatile private var lastActivity=""
    @Volatile private var observation=JSONObject()
    @Volatile private var probeDetails=JSONObject()
    private var lastReason=""
    @Volatile private var lastDetectorReason=""
    private var lastTraceProbe=""
    private val recent=java.util.ArrayDeque<JSONObject>()
    private fun trace(value:JSONObject) = synchronized(recent) {
        recent.addLast(value.put("at",System.currentTimeMillis()))
        while(recent.size>32)recent.removeFirst()
    }
    @Volatile private var receivedEvents=0L
    @Volatile private var selectedEvents=0L
    @Volatile private var windowEvents=0L
    @Volatile private var lastEventPackage=""
    fun ready()=service.ledger.channels.automaticEnabled() && CaptureRuntime.running &&
        service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun event(event:AccessibilityEvent,receivedAt:Long) {
        receivedEvents++
        lastEventPackage=event.packageName?.toString().orEmpty()
        if(lastEventPackage in ScreenCaptureService.PACKAGES || event.eventType==AccessibilityEvent.TYPE_WINDOWS_CHANGED && event.packageName==null)
            trace(JSONObject().put("kind","event").put("type",event.eventType).put("window",event.windowId)
                .put("changes",event.windowChanges).put("package",lastEventPackage).put("class",event.className?.toString().orEmpty().take(180)))
        if(event.eventType==AccessibilityEvent.TYPE_WINDOWS_CHANGED && event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED!=0) {
            activities.remove(event.windowId);packages.remove(event.windowId)
        }
        if(event.eventType==AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            windowEvents++
            // Window-manager events need not contain a package/class. The activity's
            // first event can precede publication of its usable window (HyperOS).
            // Re-read the selected window when it becomes available; readPage still
            // requires cached eligible-activity evidence and verifies its actual owner.
            if(event.packageName==null) {
                lastEventAt=SystemClock.elapsedRealtime()
                schedule(RecognitionTiming.Trigger(receivedAt,null,event.windowId))
                return
            }
        }
        val pkg=event.packageName?.toString()?:return
        if(!CapturePrivacy.manualPackageAllowed(pkg))return
        if(event.eventType==AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val name=event.className?.toString().orEmpty()
            // Window-state events also come from custom Views. Only a declared
            // activity (or known payment activity when OEM visibility blocks getActivityInfo)
            // can identify the page; a View class must not replace it.
            val looksLikeActivity=name.contains('.') && !name.startsWith("android.") && !name.startsWith("com.android.")
            val declared=looksLikeActivity && runCatching {
                service.packageManager.getActivityInfo(
                    android.content.ComponentName(pkg,name),
                    android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
                )
            }.isSuccess
            val fallbackKnown=looksLikeActivity && !declared &&
                service.ledger.channels.autoAllowed(pkg) &&
                PaymentPageDetector.isKnownPaymentActivity(pkg,name)
            if(declared || fallbackKnown) {
                lastActivity=name
                recentActivities[pkg]=RecentActivity(name,receivedAt)
                if(event.windowId>=0) {
                    if(activities.size>64) { activities.clear();packages.clear() }
                    activities[event.windowId]=name
                    packages[event.windowId]=pkg
                }
            }
        }
        if(!service.ledger.channels.autoAllowed(pkg))return
        if(event.windowId>=0) {
            if(packages.size>64)packages.clear()
            packages[event.windowId]=pkg
            if(activities[event.windowId].isNullOrEmpty()) {
                val recent=recentActivities[pkg]
                if(recent!=null && receivedAt-recent.at<=RECENT_ACTIVITY_WINDOW_MS &&
                    !PaymentVisits.isNavigation(pkg,recent.name) && PaymentPageDetector.eligibleActivity(pkg,recent.name)) {
                    activities[event.windowId]=recent.name
                }
            }
        }
        if(event.eventType==AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val activity=activities[event.windowId].orEmpty()
            // Chat/home content changes cannot become a payment result without
            // an activity/window transition. Keep those transition events for
            // first-result readiness and owner-verified visit resets.
            if(PaymentVisits.isNavigation(pkg,activity) || !PaymentPageDetector.eligibleActivity(pkg,activity))return
        }
        selectedEvents++
        lastEventAt=SystemClock.elapsedRealtime()
        schedule(RecognitionTiming.Trigger(receivedAt,pkg,event.windowId))
    }
    @Synchronized fun schedule(trigger:RecognitionTiming.Trigger?=null) {
        if(!ready())return
        checkRequests++;checks.trySend(trigger)
        if(check?.isActive==true)return
        // A new window can arrive during the final query of an earlier pass.
        // Keep one pending wakeup instead of dropping all events while busy.
        check=service.ledger.scope.launch(start=CoroutineStart.LAZY) {
            for(request in checks) {
                if(!ready())continue
                checking=true;checkPasses++
                try { inspectCurrentPage(request) } finally { checking=false }
            }
        }
        check!!.start()
    }
    private suspend fun inspectCurrentPage(trigger:RecognitionTiming.Trigger?) {
        // Each event-driven pass is bounded (~2.5s total). A quiet page does not cause polling,
        // while still covering WeChat payment-transition animations without dropping out early.
        val firstCheckAt=SystemClock.elapsedRealtime()
        val delays=longArrayOf(100,120,140,160,200,220,250,280,300,350,400,0)
        for(attempt in delays.indices) {
            if(!ready())return
            val match=readMatch()
            if(match!=null && service.automaticCaptureAvailable()) {
                val key="${match.windowId}|${match.activity}"
                if((rejectedEvents[key]?:-1L)<lastEventAt && claims.observe(match) && claims.claim(match)) {
                    service.ledger.executionLog.event("payment_auto","detection","matched",diagnostics())
                    val timing=when(match.packageName) {
                        PaymentApps.ALIPAY, PaymentApps.WECHAT -> RecognitionTiming(
                            trigger?.startFor(match.packageName,match.windowId,attempt),firstCheckAt,SystemClock::elapsedRealtime)
                        else -> null
                    }
                    capture(match,timing);return
                }
            }
            val waitMs=delays[attempt]
            if(waitMs>0)delay(waitMs)
        }
    }
    @Synchronized private fun lateProbeReady() {
        if(ScreenCaptureService.current!==service || !ready() || lateWakeEventAt==lastEventAt)return
        // A timed-out Binder read can finish after all retries. Wake once per
        // external event batch; discard its old page and revalidate the current one.
        lateWakeEventAt=lastEventAt
        trace(JSONObject().put("kind","late_probe_ready"))
        schedule()
    }
    /** A rejected preflight is not a completed visit. Permanent (privacy) rejections wait for
     * a later UI event; transient acquisition hiccups allow bounded retries on the settled page. */
    fun rejectFrame(match:PaymentMatch,permanent:Boolean=true) {
        val key="${match.windowId}|${match.activity}"
        claims.release(match)
        if(permanent) {
            rejectedEvents[key]=lastEventAt
            retryCounts.remove(key)
        } else {
            val count=(retryCounts[key] ?: 0) + 1
            retryCounts[key]=count
            if(count>=MAX_TRANSIENT_RETRIES) {
                rejectedEvents[key]=lastEventAt
                retryCounts.remove(key)
            }
        }
    }
    suspend fun readMatch():PaymentMatch?=readLock.withLock {
        if(!ready())return@withLock null
        val result=readPage()
        val page=result.value
        val allowedPage=page?.takeIf { service.ledger.channels.autoAllowed(it.packageName) }
        val match=allowedPage?.let(visits::detect)
        val detectorReason=when {
            match!=null -> "matched"
            allowedPage!=null -> PaymentPageDetector.diagnose(allowedPage).reason
            else -> ""
        }
        lastDetectorReason=detectorReason
        val reason=if(match!=null)"matched" else "not_completed_single_payment:${result.outcome}"
        observation=JSONObject().put("activity",match?.activity?:lastActivity).put("package",match?.packageName.orEmpty())
            .put("outcome",reason).put("detectorReason",detectorReason).put("observedAt",System.currentTimeMillis())
        if(reason!=lastReason) { lastReason=reason;service.ledger.executionLog.event("payment_auto","page_probe",reason,diagnostics()) }
        val traceKey="$reason:$detectorReason:${probeDetails.optString("stage")}:${probeDetails.optInt("selectedWindow",-1)}"
        if(traceKey!=lastTraceProbe) {
            lastTraceProbe=traceKey
            trace(JSONObject().put("kind","probe").put("outcome",reason).put("detectorReason",detectorReason).put("probe",JSONObject(probeDetails.toString())))
        }
        match
    }
    /** Query again at the acquisition boundary. Old matches never authorize a new frame;
     * dynamic promo text changes below the paid total keep the same verified eventIdentity. */
    suspend fun confirms(match:PaymentMatch):Boolean=readLock.withLock {
        val page=readPage(match.packageName,match.windowId,timeout=1500).value?:return@withLock false
        visits.detect(page)?.let {
            it.packageName==match.packageName && it.windowId==match.windowId &&
                it.activity==match.activity && it.eventIdentity==match.eventIdentity
        }==true
    }
    suspend fun manualCheck(pkg:String,window:Int):CaptureProbeResult<PaymentPage> = readLock.withLock {
        val result=readManualCapturePage { readPage(pkg,window,700,automatic=false) }
        val accepted=result.value?.let(CapturePrivacy::manualAllowed)==true
        service.ledger.executionLog.event("ocr","preflight",if(accepted)"accepted" else "blocked",
            JSONObject().put("package",pkg).put("window",window).put("probeOutcome",result.outcome).put("probe",JSONObject(probeDetails.toString())))
        result
    }
    private fun freshRecentEligible(now:Long):Pair<String,String>? {
        val candidates=recentActivities.entries.mapNotNull { (pkg,recent) ->
            if(service.ledger.channels.autoAllowed(pkg) && now-recent.at<=RECENT_ACTIVITY_WINDOW_MS &&
                !PaymentVisits.isNavigation(pkg,recent.name) && PaymentPageDetector.eligibleActivity(pkg,recent.name)) {
                Triple(pkg,recent.name,recent.at)
            } else null
        }
        return candidates.maxByOrNull { it.third }?.let { it.first to it.second }
    }
    private suspend fun readPage(expectedPackage:String?=null,expectedWindow:Int?=null,timeout:Long=1200,automatic:Boolean=true):CaptureProbeResult<PaymentPage> =
        probe.readResultCancellable(timeout,onLateResult=::lateProbeReady) { isCancelled ->
            if(isCancelled())return@readResultCancellable null
            if(Build.VERSION.SDK_INT>=33)service.clearAccessibilityCache()
            val now=SystemClock.elapsedRealtime()
            val detail=JSONObject().put("stage","windows").put("at",System.currentTimeMillis())
            fun missing(stage:String):PaymentPage? { probeDetails=JSONObject(detail.toString()).put("stage",stage);return null }
            val available=service.windows
            detail.put("windowCount",available.size)
            var inferredActivity=""
            val root=try {
                val selected=selectCaptureWindow(available.map { CaptureWindow(it.id,it.type,it.isActive,it.isFocused,it.layer,null,it.isInPictureInPictureMode) })?:return@readResultCancellable missing("no_selected_window")
                detail.put("selectedWindow",selected.id).put("selectedType",selected.type)
                if(selected.type!=android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION)return@readResultCancellable missing("not_application_window")
                var activity=activities[selected.id].orEmpty()
                var pkg=packages[selected.id] ?: if(!automatic)expectedPackage.orEmpty() else ""
                if(automatic && pkg.isEmpty()) {
                    // When TYPE_WINDOW_STATE_CHANGED announced an eligible activity with
                    // windowId=-1 (or before window promotion), bind it only if an auto-allowed
                    // package was recently active; unselected apps still never get traversed.
                    val fallback=freshRecentEligible(now)
                    if(fallback!=null) {
                        pkg=fallback.first
                        inferredActivity=fallback.second
                    }
                } else if(automatic && activity.isEmpty() && service.ledger.channels.autoAllowed(pkg)) {
                    val recent=recentActivities[pkg]
                    if(recent!=null && now-recent.at<=RECENT_ACTIVITY_WINDOW_MS) {
                        activity=recent.name
                        inferredActivity=recent.name
                    }
                }
                detail.put("cachedPackage",pkg).put("cachedActivity",activity.ifEmpty { inferredActivity })
                if(expectedWindow!=null && selected.id!=expectedWindow || expectedPackage!=null && pkg!=expectedPackage)return@readResultCancellable missing("target_changed")
                if(automatic && !service.ledger.channels.autoAllowed(pkg))return@readResultCancellable missing("application_not_selected")
                if(!automatic && !CapturePrivacy.manualPackageAllowed(pkg))return@readResultCancellable missing("activity_not_eligible")
                available.firstOrNull { it.id==selected.id }?.let {
                    if(Build.VERSION.SDK_INT>=33)it.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST) else it.root
                }
            } finally { available.forEach { it.recycle() } }?:return@readResultCancellable missing("root_unavailable")
            val pkg=root.packageName?.toString().orEmpty()
            detail.put("rootPackage",pkg).put("rootWindow",root.windowId)
            if(root.windowId!=detail.optInt("selectedWindow",-1) ||
                !CapturePrivacy.manualPackageAllowed(pkg) || expectedPackage!=null && pkg!=expectedPackage ||
                automatic && (!service.ledger.channels.autoAllowed(pkg) || pkg!=detail.optString("cachedPackage"))) { root.recycle();return@readResultCancellable missing("root_package_mismatch") }
            val window=root.windowId
            if(automatic && inferredActivity.isNotEmpty()) {
                packages[window]=pkg
                if(activities[window].isNullOrEmpty())activities[window]=inferredActivity
            }
            val activity=activities[window].orEmpty().ifEmpty { inferredActivity }
            if(automatic && (PaymentVisits.isNavigation(pkg,activity) || !PaymentPageDetector.eligibleActivity(pkg,activity))) {
                // Navigation is evidence only for the selected, owner-verified
                // window. Return metadata without reading ordinary app content.
                // PaymentVisits consumes it after the probe returns on time;
                // a late Binder result must not mutate the payment identity.
                root.recycle();probeDetails=JSONObject(detail.toString()).put("stage","navigation_metadata")
                return@readResultCancellable PaymentPage(pkg,window,activity,emptyList())
            }
            val queue=java.util.ArrayDeque<Pair<AccessibilityNodeInfo,Int>>()
            queue.add(root to 0)
            val texts=mutableListOf<String>();var editable=false;var count=0;var chars=0;var clipped=false
            try {
                while(queue.isNotEmpty()) {
                    if(isCancelled()) {
                        detail.put("limit","cancelled")
                        clipped=true;break
                    }
                    val (node,depth)=queue.removeFirst()
                    try {
                        // Keep bounded traversal and reject any partial tree, including one
                        // whose unvisited children might contain an authentication field.
                        // FLAG_INCLUDE_NOT_IMPORTANT_VIEWS expands WeChat LiteApp/Framework trees
                        // well past 400 containers; 1200 nodes keeps safety while preventing false clips.
                        if(++count>1200 || depth>64) {
                            detail.put("limit",if(count>1200)"nodes" else "depth").put("depth",depth)
                            clipped=true;break
                        }
                        if(node.isVisibleToUser) {
                            // Never read the value or description of a password/input field.
                            if(node.isEditable || node.isPassword) { editable=true;break }
                            listOfNotNull(node.text?.toString(),node.contentDescription?.toString()).distinct().forEach {
                                chars+=it.length
                                if(it.isNotBlank() && it.length<=2048)texts.add(it)
                            }
                        }
                        if(chars>32000) { detail.put("limit","text");clipped=true;break }
                        for(i in 0 until node.childCount.coerceAtMost(160))node.getChild(i)?.let { queue.add(it to depth+1) }
                        if(node.childCount>160) { detail.put("limit","children");clipped=true }
                    } finally { node.recycle() }
                }
            } finally { queue.forEach { it.first.recycle() } }
            detail.put("nodes",count).put("textCount",texts.size).put("editable",editable)
            probeDetails=JSONObject(detail.toString()).put("stage",if(clipped)"tree_limit" else "page_read")
            if(clipped)null else PaymentPage(pkg,window,activity,texts,editable)
        }
    fun diagnostics()=JSONObject(observation.toString()).put("enabled",service.ledger.channels.automaticEnabled())
        .put("probe",JSONObject(probeDetails.toString())).put("flags",service.serviceInfo.flags)
        .put("detectorReason",lastDetectorReason)
        .put("serviceRunning",CaptureRuntime.running).put("receivedEvents",receivedEvents).put("selectedEvents",selectedEvents)
        .put("windowEvents",windowEvents)
        .put("lastEventPackage",lastEventPackage).put("eventPackages",org.json.JSONArray(service.serviceInfo.packageNames?.toList().orEmpty()))
        .put("applications",org.json.JSONArray(service.ledger.channels.selectedAutoPackages().toList()))
        .put("recent",synchronized(recent) { org.json.JSONArray(recent.map { JSONObject(it.toString()) }) })
        .put("lastActivity",lastActivity)
        .put("checking",checking).put("checkRequests",checkRequests).put("checkPasses",checkPasses)
        .put("lastEventAgoMs",if(lastEventAt==0L)-1 else SystemClock.elapsedRealtime()-lastEventAt)
    @Synchronized fun stop() { check?.cancel();check=null;while(checks.tryReceive().isSuccess)Unit;claims.reset();rejectedEvents.clear();retryCounts.clear() }
    override fun close() { stop();checks.close();probe.close();activities.clear();packages.clear();recentActivities.clear() }

    companion object {
        private const val RECENT_ACTIVITY_WINDOW_MS=8_000L
        private const val MAX_TRANSIENT_RETRIES=2
    }
}
