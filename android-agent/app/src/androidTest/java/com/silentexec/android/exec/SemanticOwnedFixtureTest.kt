package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Dialog
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.R
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.exec.FixtureSemanticResolver.Kind
import com.silentexec.android.exec.FixtureSemanticResolver.Node
import com.silentexec.android.exec.FixtureSemanticResolver.Proposal
import com.silentexec.android.exec.FixtureSemanticResolver.Target
import com.silentexec.android.exec.FixtureSemanticResolver.Window
import org.junit.Test

/** Two local, synthetic UI steps; no model or execution against third-party apps. */
class SemanticOwnedFixtureTest {
    private data class Snapshot(val stamp: Window, val refs: List<Pair<Node, AccessibilityNodeInfo>>) {
        val nodes get() = refs.map { it.first }
    }
    @Test fun exactSemanticTargetsAreVerifiedOnArabicAndEnglishScreens() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(InstrumentationRegistry.getArguments().getString("semanticFixture") == "true")
        check(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        fun shell(cmd: String) = automation.executeShellCommand(cmd).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        check(oldServices in listOf("", "null"))
        check(oldEnabled in listOf("", "null", "0", "1"))
        fun mark(value: String) = Log.i("SemanticFixtureQA",value)
        fun await(label:String, timeout:Long=20_000, condition:()->Boolean) {
            val end=SystemClock.uptimeMillis()+timeout
            while(SystemClock.uptimeMillis()<end) {
                if(condition()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        var changed = false
        var activity: MainActivity? = null
        var dialog: Dialog? = null
        try {
            val launched=inst.startActivitySync(Intent(ctx,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity=launched
            changed=true
            shell("settings put secure enabled_accessibility_services ${component.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            await("Service unavailable",30_000) {
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                    it.resolveInfo?.serviceInfo?.let { s -> ComponentName(s.packageName,s.name)==component } == true
                } && SilentExecAccessibilityService.get()!=null
            }
            val svc=checkNotNull(SilentExecAccessibilityService.get())
            mark("service_bound")
            fun snapshot(): Snapshot? {
                val root=svc.rootInActiveWindow ?: return null
                val win=root.window ?: return null
                if(root.packageName?.toString()!=ctx.packageName || win.type!=AccessibilityWindowInfo.TYPE_APPLICATION ||
                    !win.isActive || win.id!=root.windowId) return null
                val r=Rect();win.getBoundsInScreen(r)
                val stamp=Window(ctx.packageName,win.id,launched.display?.rotation ?: return null,
                    listOf(r.left,r.top,r.right,r.bottom))
                val refs=mutableListOf<Pair<Node,AccessibilityNodeInfo>>()
                fun walk(n:AccessibilityNodeInfo, depth:Int) {
                    if(depth>12 || refs.size>=100) return
                    if(n.isVisibleToUser && n.packageName?.toString()==ctx.packageName && n.windowId==win.id) {
                        val b=Rect();n.getBoundsInScreen(b)
                        // No actual user data: fixture-only controls and static labels.
                        refs.add(Node(ctx.packageName,n.windowId,n.viewIdResourceName.orEmpty(),
                            n.text?.toString().orEmpty(),n.contentDescription?.toString().orEmpty(),
                            n.className?.toString().orEmpty(),listOf(b.left,b.top,b.right,b.bottom),
                            n.isVisibleToUser,n.isEnabled,n.isClickable,n.isEditable,n.isPassword) to n)
                    }
                    for(i in 0 until n.childCount) n.getChild(i)?.let { walk(it,depth+1) }
                }
                walk(root,0)
                return Snapshot(stamp,refs)
            }
            fun observe(): Snapshot? {
                var s:Snapshot?=null
                inst.runOnMainSync { s=snapshot() }
                return s
            }
            fun proposal(target:Target): Proposal {
                val s=checkNotNull(observe())
                return checkNotNull(FixtureSemanticResolver.propose(s.stamp,s.nodes,target,SystemClock.uptimeMillis()))
            }
            fun dispatch(p:Proposal,value:String?=null):Boolean {
                var ok=false
                inst.runOnMainSync {
                    val fresh=snapshot() ?: return@runOnMainSync
                    val key=FixtureSemanticResolver.revalidate(p,fresh.stamp,fresh.nodes,SystemClock.uptimeMillis()) ?: return@runOnMainSync
                    val node=fresh.refs.singleOrNull { it.first==key }?.second ?: return@runOnMainSync
                    ok=when(p.target.kind) {
                        Kind.CLICK -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        Kind.TYPE -> node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,checkNotNull(value)) })
                    }
                }
                return ok
            }
            fun resource(id:Int)=ctx.resources.getResourceName(id)
            for (arabic in listOf(false,true)) {
                val locale=if(arabic)"ar" else "en"
                val search=if(arabic)"بحث" else "Search"
                val value=if(arabic)"أحمد اختبار" else "Ahmed fixture"
                var clicked=0
                lateinit var field:EditText
                lateinit var layout:LinearLayout
                lateinit var searchButton:Button
                lateinit var duplicate:Button
                inst.runOnMainSync {
                    layout=LinearLayout(launched).apply {
                        orientation=LinearLayout.VERTICAL
                        layoutDirection=if(arabic)View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    }
                    searchButton=Button(launched).apply {
                        id=R.id.qa_semantic_search
                        text=search
                        contentDescription=search
                        setOnClickListener {
                            clicked++
                            layout.removeView(this)
                            layout.removeView(duplicate)
                            field=EditText(launched).apply {
                                id=R.id.qa_semantic_input
                                contentDescription=if(arabic)"حقل البحث" else "Search field"
                                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            }
                            layout.addView(field)
                        }
                    }
                    duplicate=Button(launched).apply {
                        id=R.id.qa_semantic_duplicate
                        text=search
                        contentDescription=search
                        setOnClickListener { error("Wrong synthetic target clicked") }
                    }
                    layout.addView(searchButton)
                    layout.addView(duplicate)
                    launched.setContentView(layout)
                }
                val id=resource(R.id.qa_semantic_search)
                await("Search buttons not visible") { observe()?.nodes?.count { it.label==search || it.description==search } == 2 }
                val s=checkNotNull(observe())
                val target=Target(id,search,Kind.CLICK)
                check(FixtureSemanticResolver.propose(s.stamp,s.nodes,Target(null,search,Kind.CLICK),SystemClock.uptimeMillis())==null)
                check(FixtureSemanticResolver.propose(s.stamp,s.nodes,Target("missing:id",search,Kind.CLICK),SystemClock.uptimeMillis())==null)
                val p=proposal(target)
                fun clickPlan(): IndexedPlanningWindow {
                    val fresh=checkNotNull(observe())
                    val n=fresh.nodes.single { it.id==id }
                    val b=n.bounds
                    // Android buttons may expose transformed text (e.g. SEARCH)
                    // while retaining the mixed-case content description. Build
                    // the identity from observed fields using the real compressor,
                    // not a fabricated label from the test's desired instruction.
                    check(n.label.equals(search,ignoreCase=true) || n.description.equals(search,ignoreCase=true))
                    val elements=TreeCompressor.compress(listOf(UiNodeSnapshot(
                        id=1,className=n.role,text=n.label,contentDescription=n.description,resourceId=n.id,
                        left=b[0],top=b[1],right=b[2],bottom=b[3],isVisible=n.visible,
                        isClickable=n.clickable,isEditable=n.editable)))
                    check(elements.single().resourceId==id && elements.single().isClickable)
                    return IndexedPlanningWindow(ctx.packageName,fresh.stamp.id,launched.resources.configuration.orientation,elements)
                }
                fun applyClick(plan:IndexedPlanningWindow,index:Int=1):UiClickOutcome {
                    var result:UiClickOutcome?=null
                    inst.runOnMainSync {
                        val active=checkNotNull(svc.rootInActiveWindow)
                        check(active.packageName?.toString()==ctx.packageName)
                        result=IndexedClickTarget.click(active,plan,index,{svc.rootInActiveWindow},
                            {launched.resources.configuration.orientation})
                    }
                    return checkNotNull(result)
                }
                val selected=clickPlan()
                check(applyClick(selected,999) !is UiClickOutcome.Dispatched)
                check(applyClick(selected.copy(orientation=-1)) !is UiClickOutcome.Dispatched)
                check(applyClick(selected.copy(elements=selected.elements.map { it.copy(isClickable=false) })) !is UiClickOutcome.Dispatched)
                check(applyClick(selected.copy(elements=selected.elements.map { it.copy(resourceId=resource(R.id.qa_semantic_duplicate)) })) !is UiClickOutcome.Dispatched)
                check(applyClick(selected.copy(elements=selected.elements.map { it.copy(centerY=it.centerY+10) })) !is UiClickOutcome.Dispatched)
                inst.runOnMainSync {
                    searchButton.isEnabled=false
                    // The numeric target is forbidden from both coordinate fallbacks.
                    check(svc.performGestureTap("#1") is UiClickOutcome.TargetNotFound)
                    check(svc.performShizukuTap("#1") is UiClickOutcome.TargetNotFound)
                }
                await("Disabled search button not visible") { observe()?.nodes?.any { it.id==id && !it.enabled }==true }
                check(applyClick(selected) !is UiClickOutcome.Dispatched)
                inst.runOnMainSync { searchButton.isEnabled=true; check(clicked==0) }
                await("Enabled search button not visible") { observe()?.nodes?.any { it.id==id && it.enabled }==true }
                check(FixtureSemanticResolver.revalidate(p,s.stamp,s.nodes,p.observedMs+5001)==null)
                check(FixtureSemanticResolver.revalidate(p,s.stamp,s.nodes.map { if(it==p.node) it.copy(enabled=false) else it },p.observedMs)==null)
                check(FixtureSemanticResolver.revalidate(p,s.stamp,s.nodes.map { if(it==p.node) it.copy(password=true) else it },p.observedMs)==null)
                // Change actual owned window after observation. Must not click.
                inst.runOnMainSync {
                    dialog=Dialog(launched).apply {
                        setContentView(TextView(launched).apply { text="Synthetic dialog" })
                        show()
                    }
                }
                await("Dialog did not replace active window") { observe()?.stamp?.id?.let { it!=p.stamp.id }==true }
                check(!dispatch(p))
                check(applyClick(selected) !is UiClickOutcome.Dispatched)
                inst.runOnMainSync { check(clicked==0); dialog?.dismiss(); dialog=null }
                await("Original window not restored") { observe()?.nodes?.any { it.id==id }==true }
                val freshClick=clickPlan()
                val clickOutcome=applyClick(freshClick)
                check(clickOutcome is UiClickOutcome.Dispatched) {
                    "Synthetic indexed click failed: outcome=$clickOutcome plan=$freshClick observed=${observe()?.nodes?.filter { it.id==id }}"
                }
                await("Verified next screen missing input") { observe()?.nodes?.any { it.id==resource(R.id.qa_semantic_input) && it.editable }==true }
                inst.runOnMainSync { check(clicked==1) }
                val input=proposal(Target(resource(R.id.qa_semantic_input),null,Kind.TYPE))
                check(dispatch(input,value))
                await("Typed value not verified") { observe()?.nodes?.any { it.id==resource(R.id.qa_semantic_input) && it.label==value }==true }
                inst.runOnMainSync { check(field.text.toString()==value && clicked==1) }
                check(!dispatch(p)) // old button no longer exists; no fallback
                check(applyClick(freshClick) !is UiClickOutcome.Dispatched)
                mark("${locale}_indexed_click_rejects_invalid_stale_disabled_and_no_coordinate_fallback")
                mark("${locale}_two_step_unique_id_click_then_verified_text")

                // Exercise the actual production indexed input helper, strictly
                // against the app-owned synthetic window. Focus a decoy field
                // to prove that stale or invalid IDs never type into it.
                lateinit var decoy: EditText
                inst.runOnMainSync {
                    decoy=EditText(launched).apply {
                        this.id=R.id.qa_semantic_duplicate
                        contentDescription="Decoy"
                        setText("untouched")
                    }
                    layout.addView(decoy)
                    decoy.requestFocus()
                }
                await("Second input not visible") { observe()?.nodes?.any { it.id==resource(R.id.qa_semantic_duplicate) && it.editable }==true }
                fun plannedInput(): IndexedPlanningWindow {
                    val fresh=checkNotNull(observe())
                    val fieldNode=fresh.nodes.single { it.id==resource(R.id.qa_semantic_input) }
                    val b=fieldNode.bounds
                    val label=when {
                        fieldNode.label.isNotBlank() && fieldNode.description.isNotBlank() &&
                            !fieldNode.label.equals(fieldNode.description,ignoreCase=true) ->
                            "${fieldNode.label} (${fieldNode.description})"
                        fieldNode.label.isNotBlank() -> fieldNode.label
                        else -> fieldNode.description
                    }
                    return IndexedPlanningWindow(ctx.packageName,fresh.stamp.id,launched.resources.configuration.orientation,
                        listOf(CompressedUiElement(1,fieldNode.role.substringAfterLast('.'),label,
                            (b[0]+b[2])/2,(b[1]+b[3])/2,fieldNode.clickable,true,false,false,false,false,fieldNode.id)))
                }
                val before=plannedInput()
                val newValue=if(arabic)"١٢٣ اختبار" else "123 fixture"
                fun applyIndexed(plan:IndexedPlanningWindow,index:Int=1):UiTypeOutcome {
                    var result:UiTypeOutcome?=null
                    inst.runOnMainSync {
                        val active=checkNotNull(svc.rootInActiveWindow)
                        check(active.packageName?.toString()==ctx.packageName)
                        result=IndexedInputTarget.type(active,plan,index,newValue,false,
                            {svc.rootInActiveWindow},{launched.resources.configuration.orientation})
                    }
                    return checkNotNull(result)
                }
                check(applyIndexed(before,999) !is UiTypeOutcome.Typed)
                check(applyIndexed(before.copy(elements=before.elements.map { it.copy(resourceId="fixture:id/missing") })) !is UiTypeOutcome.Typed)
                inst.runOnMainSync {
                    field.isEnabled=false
                }
                await("Disabled input not visible") { observe()?.nodes?.any { it.id==resource(R.id.qa_semantic_input) && !it.enabled }==true }
                check(applyIndexed(before) !is UiTypeOutcome.Typed)
                inst.runOnMainSync {
                    check(field.text.toString()==value && decoy.text.toString()=="untouched")
                    field.isEnabled=true
                    dialog=Dialog(launched).apply {
                        setContentView(TextView(launched).apply { text="Synthetic input dialog" })
                        show()
                    }
                }
                await("Input window did not change") { observe()?.stamp?.id?.let { it!=before.windowId }==true }
                check(applyIndexed(before) !is UiTypeOutcome.Typed)
                inst.runOnMainSync { dialog?.dismiss(); dialog=null }
                await("Input window not restored") { observe()?.nodes?.any { it.id==resource(R.id.qa_semantic_input) && it.enabled }==true }
                val correct=plannedInput()
                check(applyIndexed(correct) is UiTypeOutcome.Typed)
                inst.runOnMainSync { check(field.text.toString()==newValue && decoy.text.toString()=="untouched") }
                mark("${locale}_indexed_input_rejects_stale_disabled_missing_and_ignores_decoy_focus")
            }
            check(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork==null)
            mark("stale_ambiguous_disabled_password_rejected_no_model_or_network")
        } finally {
            inst.runOnMainSync { dialog?.dismiss(); activity?.finish() }
            if(changed) {
                if(oldServices in listOf("","null")) shell("settings delete secure enabled_accessibility_services") else shell("settings put secure enabled_accessibility_services $oldServices")
                if(oldEnabled in listOf("","null")) shell("settings delete secure accessibility_enabled") else shell("settings put secure accessibility_enabled $oldEnabled")
            }
        }
    }
}
