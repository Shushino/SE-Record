package com.shushino.serecord

import android.content.*
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.*
import android.widget.*
import com.jemcik.jemrec.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs

internal fun command(ctx:Context, action:String) {
    runCatching {ctx.startService(Intent(ctx,PlaybackService::class.java).setAction(action))}
        .onFailure { Toast.makeText(ctx,"Use the recording notification",Toast.LENGTH_SHORT).show() }
}

// Process-scoped shortcut. Does not keep an idle service, projection or audio reader alive.
internal object FloatingControl {
    val mode=MutableStateFlow(1)
    private val dismissed=MutableStateFlow(false)
    private var expanded=false
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var watching=false
    private var view:View?=null
    private var x=20
    private var y=280
    fun opened(context:Context){
        val ctx=context.applicationContext
        mode.value=ctx.getSharedPreferences("studio",0).getInt("overlay",1)
        dismissed.value=false
        if(watching){refresh(ctx);return}
        watching=true
        scope.launch {
            launch {
                liveMeeting.collectLatest { session ->
                    session?.paused?.drop(1)?.collect { refresh(ctx) }
                }
            }
            combine(probe.map { it.phase }.distinctUntilChanged(),liveMeeting,mode,dismissed){a,b,c,d->
                listOf(a,b!=null,c,d)
            }.collect { refresh(ctx) }
        }
    }
    fun refresh(ctx:Context){
        val wm=ctx.getSystemService(WindowManager::class.java)?:return
        view?.let {runCatching {wm.removeView(it)}}
        view=null
        val phase=probe.value.phase
        val active=phase in listOf(Phase.ACTIVE,Phase.PAUSED)
        val session=liveMeeting.value
        val meeting=session!=null
        val paused=session?.paused?.value ?: (phase==Phase.PAUSED)
        if(!active && !meeting)expanded=false
        if(mode.value==0 || dismissed.value || (!active && !meeting && mode.value!=2) ||
            !Settings.canDrawOverlays(ctx) || probe.value.phase==Phase.CONSENT)return
        val density=ctx.resources.displayMetrics.density
        fun dp(value:Int)=(density*value).toInt()
        val size=dp(52)
        val dark=0xff211d3a.toInt()
        val light=0xfff7f2ff.toInt()
        val accent=0xffff8a75.toInt()
        val params=WindowManager.LayoutParams(size,size,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.LEFT }
        val bar=LinearLayout(ctx).apply {
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            background=GradientDrawable().apply{cornerRadius=size/2f;setColor(dark)}
            elevation=dp(4).toFloat()
        }
        val menu=LinearLayout(ctx).apply { orientation=LinearLayout.HORIZONTAL; visibility=View.GONE }
        val handle=TextView(ctx).apply {
            gravity=Gravity.CENTER
            textSize=19f
            setTextColor(dark)
            background=GradientDrawable().apply{
                shape=GradientDrawable.OVAL
                setColor(if(active || meeting)accent else light)
            }
        }
        bar.addView(handle,size,size)
        bar.addView(menu)
        fun position(){
            val bounds=wm.currentWindowMetrics.bounds
            x=x.coerceIn(0,(bounds.width()-size).coerceAtLeast(0))
            y=y.coerceIn(0,(bounds.height()-size).coerceAtLeast(0))
            val left=x>=(bounds.width()-size)/2
            bar.layoutDirection=if(left) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            params.width=if(menu.visibility==View.VISIBLE) size+dp(48)*menu.childCount else size
            params.x=(if(left)x+size-params.width else x).coerceIn(0,(bounds.width()-params.width).coerceAtLeast(0))
            params.y=y
        }
        fun update(expand:Boolean){
            expanded=expand
            menu.visibility=if(expand)View.VISIBLE else View.GONE
            handle.text=when {
                expand -> "\u2212"
                paused -> "\u2161"
                active || meeting -> "\u25cf"
                else -> "SR"
            }
            handle.contentDescription=if(expand)"Minimize controls" else "Show recording controls"
            position()
            if(view===bar)runCatching {wm.updateViewLayout(bar,params)}
        }
        fun control(icon:String,label:String,color:Int=light,click:()->Unit){
            menu.addView(TextView(ctx).apply {
                gravity=Gravity.CENTER
                textSize=20f
                text=icon
                setTextColor(color)
                contentDescription=label
                tooltipText=label
                setOnClickListener { click() }
            },dp(48),size)
        }
        fun send(action:Int) {
            if(view!==bar || liveMeeting.value!==session)return
            if(action==2)update(false)
            if(session==null){
                if(probe.value.phase==phase) command(ctx,listOf("resume","pause","stop")[action])
                return
            }
            if(session.busy)return
            session.busy=true
            scope.launch {
                try {
                    val reply=com.jemcik.jemrec.recorder.DaemonClient.controlMeeting(ctx,session.fileName,action)
                    if(liveMeeting.value!==session)return@launch
                    when(reply){
                        "PAUSED" -> session.setPaused(true)
                        "RESUMED" -> session.setPaused(false)
                        "SAVED" -> liveMeeting.compareAndSet(session,null)
                        else -> Toast.makeText(ctx,"Control unavailable. Check the recording status.",Toast.LENGTH_LONG).show()
                    }
                } finally { session.busy=false }
            }
        }
        if(active || meeting){
            control(if(paused)"\u25b6" else "\u2161",if(paused)"Resume" else "Pause"){
                send(if(paused)0 else 1)
            }
            control("\u25a0","Stop and save",accent){send(2)}
        }else{
            control("\u2197","Open SE Record"){
                update(false)
                runCatching {ctx.startActivity(Intent(ctx,MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))}
            }
            control("\u2212","Hide idle shortcut"){dismissed.value=true}
        }
        handle.setOnClickListener {update(menu.visibility!=View.VISIBLE)}
        bar.setOnTouchListener { _,e->
            if(e.actionMasked==MotionEvent.ACTION_OUTSIDE)update(false)
            false
        }
        var dx=0f;var dy=0f;var moved=false
        val slop=ViewConfiguration.get(ctx).scaledTouchSlop
        handle.setOnTouchListener { v,e->
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->{dx=e.rawX-x;dy=e.rawY-y;moved=false}
                MotionEvent.ACTION_MOVE->{
                    if(moved || abs(e.rawX-dx-x)+abs(e.rawY-dy-y)>slop){
                        moved=true
                        x=(e.rawX-dx).toInt()
                        y=(e.rawY-dy).toInt()
                        update(false)
                    }
                }
                MotionEvent.ACTION_UP->if(!moved)v.performClick()
            }
            true
        }
        update(expanded)
        runCatching {wm.addView(bar,params);view=bar}
    }
}
