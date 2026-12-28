package local.cuecast

import android.app.*
import android.view.Gravity
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.*
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.*
import android.os.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.*
import com.google.android.gms.cast.framework.*
import com.antonkarpenko.ffmpegkit.*
import java.net.*
import java.io.File
import kotlin.concurrent.thread

internal fun hasVideo(dir:File):Boolean {
    val segment=File(dir,"stream0.ts")
    if(!segment.isFile)return false
    return FFprobeKit.getMediaInformation(segment.path).mediaInformation?.streams?.any{
        it.codec=="h264" && (it.height?:0L)>0 && (it.width?:0L)>0
    }==true
}
internal const val MAX_RETRIES=2

class Options:OptionsProvider {
    override fun getCastOptions(context:Context)=CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).build()
    override fun getAdditionalSessionProviders(context:Context):List<SessionProvider>?=null
}

class Relay:Service(){
    override fun onBind(intent:Intent)=null
    override fun onCreate(){
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("cast","Casting",NotificationManager.IMPORTANCE_LOW))
        startForeground(4,Notification.Builder(this,"cast").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Stremcast • Streaming to TV").build())
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int)=START_NOT_STICKY
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Main:AppCompatActivity(){
    private lateinit var status:TextView
    private lateinit var panel:LinearLayout
    private var server:Server?=null
    private var job:FFmpegSession?=null
    private var sub:Int?=null
    private var sound:Int?=null
    private var copyableAudio=emptySet<Int>()
    private var previewRelay:Server?=null
    private var previewBase=0L
    private fun showPreview(relay:Server?,at:Long){
        val player=preview?:return
        previewRelay=relay
        previewBase=relay?.window?.startMs?:0L
        player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT,sub==null).build()
        val item=if(relay==null)MediaItem.fromUri(url) else relay.previewItem()
        player.setMediaItem(item,if(relay==null)at else (at-offset-previewBase).coerceAtLeast(0))
        player.prepare()
    }
    private var convert=false
    private var preferredAttempt=0
    private val softwareEncoder by lazy {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { it.isEncoder && it.isSoftwareOnly && "video/avc" in it.supportedTypes }?.name
    }
    private var ready=false
    private var offset=0L
    private var position=0L
    private val prefs by lazy { getSharedPreferences("player",MODE_PRIVATE) }
    private var durationMs=0L
    private var key=""
    private var delayMs=0
    private var captionTracks=emptyList<Track>()
    private var activationAttempts=0
    private fun activateCaptions(remote:com.google.android.gms.cast.framework.media.RemoteMediaClient){
        if(sub==null || !ownsMedia() || activationAttempts>=4)return
        val media=remote.mediaStatus?:return
        val ids=captionSelection(remote.mediaInfo?.mediaTracks.orEmpty(),media.activeTrackIds?:longArrayOf())?:return
        activationAttempts++
        remote.setActiveMediaTracks(ids)
    }
    private var lost=false
    private var paused=false
    private var target:String?=null
    private val handler=Handler(Looper.getMainLooper())
    private val monitor=object:Runnable{
        override fun run(){
            if(ready){
                val remote=client
                val action=linkAction(session?.isConnected==true && remote!=null,
                    session?.castDevice?.deviceId==target,ownsMedia(),lost,
                    remote?.isPlaying==true || remote?.isPaused==true || remote?.isBuffering==true)
                when(action){
                    LinkAction.WAIT -> lost=true
                    LinkAction.TRACK -> {
                        lost=false
                        if(remote!=null){
                            server?.window?.playedMs=remote.approximateStreamPosition.coerceAtLeast(0)
                            activateCaptions(remote)
                            paused=remote.isPaused
                            if(remote.isPlaying || paused){
                                save()
                                status.text=(if(paused)"Paused" else "Playing")+" on "+session?.castDevice?.friendlyName
                            }
                            when(remote.mediaStatus?.idleReason){
                                MediaStatus.IDLE_REASON_FINISHED -> {
                                    position=0
                                    prefs.edit().remove(key).apply()
                                    setResult(RESULT_OK,Intent("com.mxtech.intent.result").putExtra("end_by","playback_completion"))
                                    status.text="Playback complete"
                                    cleanup()
                                }
                                MediaStatus.IDLE_REASON_ERROR,MediaStatus.IDLE_REASON_CANCELED -> {
                                    status.text="Playback stopped. Tap Cast to resume."
                                    cleanup()
                                }
                            }
                        }
                    }
                    LinkAction.RELOAD -> play(position)
                    LinkAction.LEAVE -> {
                        status.text="TV session changed. Tap Cast to resume."
                        cleanup()
                    }
                }
                if(lost)status.text="Waiting for the TV to reconnect…"
            }
            handler.postDelayed(this,2000)
        }
    }
    private fun style():TextTrackStyle {
        val style=TextTrackStyle.fromSystemSettings(this)
        style.fontScale=listOf(0.75f,1f,1.25f,1.5f).getOrNull(prefs.getInt("size",-1))?:style.fontScale
        if(prefs.contains("color"))style.foregroundColor=prefs.getInt("color",-1)
        if(prefs.contains("background"))style.backgroundColor=prefs.getInt("background",0)
        if(prefs.contains("outline")) {
            style.edgeType=if(prefs.getBoolean("outline",true))TextTrackStyle.EDGE_TYPE_OUTLINE else TextTrackStyle.EDGE_TYPE_NONE
            style.edgeColor=android.graphics.Color.BLACK
        }
        return style
    }
    private fun settings(){
        val items=arrayOf("Size","Text colour","Background","Outline","Delay (${delayMs} ms)","Use Android defaults")
        MaterialAlertDialogBuilder(this).setTitle("Captions").setItems(items){_,i->
            val options=when(i){
                0->arrayOf("Small","Normal","Large","Extra large")
                1->arrayOf("White","Yellow","Cyan")
                2->arrayOf("Clear","Translucent black","Black")
                3->arrayOf("Off","On")
                4->(-20..20).map{"${it*250} ms"}.toTypedArray()
                else->{
                    prefs.edit().remove("size").remove("color").remove("background").remove("outline").apply()
                    delayMs=0
                    if(ready)play(current())
                    return@setItems
                }
            }
            val selected=if(i==4)delayMs/250+20 else -1
            MaterialAlertDialogBuilder(this).setTitle(items[i]).setSingleChoiceItems(options,selected){d,j->
                val edit=prefs.edit()
                when(i){
                    0->edit.putInt("size",j)
                    1->edit.putInt("color",listOf(-1,-256,-16711681)[j])
                    2->edit.putInt("background",listOf(0,0x99000000.toInt(),android.graphics.Color.BLACK)[j])
                    3->edit.putBoolean("outline",j==1)
                    4->delayMs=(j-20)*250
                }
                edit.apply()
                d.dismiss()
                if(ready){if(i==4)play(current()) else client?.setTextTrackStyle(style())}
            }.show()
        }.show()
    }
    private val source by lazy {
        Source(intent.dataString.orEmpty()) { contentResolver.openInputStream(requireNotNull(intent.data)) }
    }
    private val url get()=source.link
    private val session get()=CastContext.getSharedInstance(this).sessionManager.currentCastSession
    private val client get()=session?.remoteMediaClient
    private val accent=0xffc9b5ff.toInt()
    private val muted=0xffc9c5d1.toInt()
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun row()=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
    private fun label(value:String,size:Int=14)=TextView(this).apply {
        text=value;textSize=size.toFloat();setTextColor(muted)
    }
    private fun LinearLayout.flex(v:View,h:Int=-2)=addView(v,LinearLayout.LayoutParams(0,h,1f))
    private fun button(title:String,action:()->Unit)=MaterialButton(this, null,com.google.android.material.R.attr.materialButtonOutlinedStyle).apply{
        text=title;isAllCaps=false;setTextColor(accent);setOnClickListener{action()}
    }
    private var preview:ExoPlayer?=null
    private var dragging=false
    private var visible=false
    private lateinit var timeline:DefaultTimeBar
    private lateinit var elapsed:TextView
    private lateinit var remaining:TextView
    private lateinit var toggle:FloatingActionButton
    private lateinit var choices:LinearLayout
    private fun display(at:Long){
        elapsed.text=clockText(at)
        remaining.text=if(durationMs>0)"−"+clockText((durationMs-at).coerceAtLeast(0)+999) else "Live"
        timeline.setPosition(at)
    }
    private var seekId=0L
    private fun seek(at:Long){
        val next=at.coerceIn(0L,(durationMs-250).coerceAtLeast(0))
        save(next)
        display(next)
        val relay=server
        val remote=client
        val relative=next-offset
        val request=++seekId
        if(relay!=null && ready && !lost && ownsMedia() && remote!=null && relay.window.contains(relative)){
            val options=MediaSeekOptions.Builder().setPosition(relative).build()
            remote.seek(options).setResultCallback { result ->
                if(server!==relay || request!=seekId || !ownsMedia())return@setResultCallback
                if(!result.status.isSuccess)play(next)
                else {
                    relay.window.playedMs=relative
                    if(previewRelay!==relay)showPreview(relay,next)
                    else preview?.seekTo((relative-relay.window.startMs).coerceAtLeast(0))
                }
            }
        }else if(relay!=null)play(next)
        else if(previewRelay!=null || preview?.mediaItemCount==0)showPreview(null,next)
        else preview?.seekTo(next)
    }
    private val tick=object:Runnable{
        override fun run(){
            if(!visible || !::timeline.isInitialized)return
            if(!dragging){
                val at=current()
                display(at)
                val playing=ready && !lost && ownsMedia() && client?.isPlaying==true
                preview?.let{
                    val timeline=it.currentTimeline
                    val shift=if(timeline.isEmpty)0L else timeline.getWindow(0,androidx.media3.common.Timeline.Window()).positionInFirstPeriodMs
                    val relative=if(previewRelay==null)at else (at-offset-previewBase-shift).coerceAtLeast(0)
                    if(it.playbackState==Player.STATE_READY && kotlin.math.abs(it.currentPosition-relative)>1200)
                        it.seekTo(relative)
                    it.playWhenReady=playing
                }
                val action=if(playing)"Pause" else "Play"
                if(toggle.contentDescription!=action){
                    toggle.contentDescription=action
                    toggle.setImageResource(if(playing)androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play)
                }
            }
            handler.postDelayed(this,400)
        }
    }
    override fun onStart(){
        super.onStart()
        visible=true
        val relay=server
        if(ready && relay!=null && ownsMedia())showPreview(relay,current())
        handler.post(tick)
    }
    override fun onStop(){visible=false;handler.removeCallbacks(tick);preview?.pause();super.onStop()}
    private fun controls(title:String?,format:String){
        val screen=PlayerView(this).apply{
            useController=false
            setKeepContentOnPlayerReset(true)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        panel.addView(screen,-1,dp(196))
        screen.addOnLayoutChangeListener{v,left,_,right,_,_,_,_,_->
            val height=(right-left)*9/16
            if(height>0 && v.layoutParams.height!=height)v.layoutParams=v.layoutParams.apply{this.height=height}
        }
        val caption=label(title?:"Stremio",22).apply {
            setTextColor(-1);maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END
            setPadding(0,dp(18),0,dp(4))
        }
        panel.addView(caption)
        panel.addView(label(format))
        panel.addView(status)
        status.text="Select a TV to cast"
        timeline=DefaultTimeBar(this).apply{
            setPlayedColor(accent);setScrubberColor(accent);setUnplayedColor(0xff504c59.toInt())
            setDuration(durationMs);isEnabled=durationMs>0
            setKeyTimeIncrement(10000)
            addListener(object:TimeBar.OnScrubListener{
                override fun onScrubStart(bar:TimeBar,at:Long){
                    dragging=true
                    preview?.pause()
                    if(previewRelay!=null || preview?.mediaItemCount==0)showPreview(null,at)
                    preview?.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    onScrubMove(bar,at)
                }
                override fun onScrubMove(bar:TimeBar,at:Long){
                    display(at)
                    preview?.seekTo(at)
                }
                override fun onScrubStop(bar:TimeBar,at:Long,canceled:Boolean){
                    preview?.setSeekParameters(SeekParameters.EXACT)
                    if(!canceled)seek(at) else if(ready)showPreview(server,current()) else preview?.seekTo(current())
                    dragging=false
                }
            })
        }
        panel.addView(timeline,-1,dp(48))
        elapsed=label("");remaining=label("")
        panel.addView(row().apply{flex(elapsed);addView(remaining)})
        display(position)
        toggle=FloatingActionButton(this).apply{
            backgroundTintList=android.content.res.ColorStateList.valueOf(accent)
            imageTintList=android.content.res.ColorStateList.valueOf(0xff2b1748.toInt())
            customSize=dp(72)
            shapeAppearanceModel=shapeAppearanceModel.toBuilder().setAllCornerSizes(dp(36).toFloat()).build()
            setOnClickListener {
                if(ready && ownsMedia())client?.let {
                    paused=it.isPlaying
                    if(paused){save();it.pause()}else it.play()
                } else if(session?.isConnected==true) {paused=false;play(position)}
                else route.performClick()
            }
        }
        panel.addView(row().apply{
            setPadding(0,dp(16),0,dp(22))
            fun skip(forward:Boolean)=FrameLayout(this@Main).apply{
                val layout=if(forward)androidx.media3.ui.R.layout.exo_player_control_ffwd_button
                    else androidx.media3.ui.R.layout.exo_player_control_rewind_button
                layoutInflater.inflate(layout,this,true)
                val control=getChildAt(0) as Button
                control.layoutParams=FrameLayout.LayoutParams(dp(56),dp(56),Gravity.CENTER)
                control.text="10"
                control.contentDescription=if(forward)"Forward 10 seconds" else "Back 10 seconds"
                control.isEnabled=durationMs>0
                control.setOnClickListener{seek(current()+if(forward)10000L else -10000L)}
            }
            flex(skip(false))
            addView(toggle)
            flex(skip(true))
        })
        choices=row()
        panel.addView(choices)
        panel.addView(button("Stop and return"){finish()}.apply{strokeWidth=0;setTextColor(muted)})
        updates.addCheckButton(panel)
        preview=ExoPlayer.Builder(this).build().also{ player->
            player.volume=0f
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_TEXT,sub==null).build()
            player.addListener(object:Player.Listener{
                override fun onTracksChanged(tracks:androidx.media3.common.Tracks){
                    if(previewRelay==null)player.selectCaption(captionTracks,sub)
                }
                override fun onRenderedFirstFrame(){screen.setCustomErrorMessage(null)}
                override fun onPlayerError(error:PlaybackException){screen.setCustomErrorMessage("Preview unavailable")}
            })
            screen.player=player
            player.setMediaItem(MediaItem.fromUri(url),position)
            player.prepare()
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
    }
    private val updates by lazy { Updates(this){server!=null} }
    override fun onResume(){super.onResume();updates.refresh()}
    private lateinit var route:MediaRouteButton
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        panel=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(8),dp(20),dp(12))}
        setContentView(ScrollView(this).apply{
            setOnApplyWindowInsetsListener{v,w->
                v.setPadding(w.systemWindowInsetLeft,w.systemWindowInsetTop,w.systemWindowInsetRight,w.systemWindowInsetBottom);w
            }
            addView(panel)
        })
        route=MediaRouteButton(this)
        panel.addView(row().apply{
            flex(label("Stremcast",20).apply{setTextColor(-1);setTypeface(typeface,android.graphics.Typeface.BOLD)})
            addView(route,dp(48),dp(56))
        })
        status=label("").apply{setTextColor(accent);setPadding(0,dp(8),0,0)}
        panel.addView(status)
        panel.addView(updates.start())
        if(intent.action==Intent.ACTION_SEND){
            val shared=intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                ?:intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.let { android.net.Uri.parse(it) }
            intent.data=shared
        }
        if(intent.data?.scheme !in listOf("https","http","content","file")){
            updates.addCheckButton(panel)
            status.text="In Stremio, open a video with an external player and select Stremcast."
            return
        }
        if(intent.data?.scheme=="file"){
            val file=File(intent.data?.path.orEmpty()).canonicalFile
            if(!file.path.startsWith(android.os.Environment.getExternalStorageDirectory().canonicalPath+"/") || !file.canRead()){
                status.text="Android cannot read this file. Share the video from Files."
                return
            }
        }
        source.start()
        CastButtonFactory.setUpMediaRouteButton(this,route)
        status.text="Reading tracks… Select your TV above."
        thread {
            val info=runCatching{FFprobeKit.getMediaInformation(url).mediaInformation}.getOrNull()
            val streams=info?.streams
            runOnUiThread {
                if(isDestroyed)return@runOnUiThread
                val video=streams?.firstOrNull{it.type=="video"}
                if(video==null){status.text="Cannot read this stream. Try a fresh link in Stremio.";return@runOnUiThread}
                durationMs=((info.duration?.toDoubleOrNull()?:0.0)*1000).toLong()
                val title=intent.getStringExtra("title")?.takeIf{it.isNotBlank()}
                key=progressKey(title?.let{"$it/$durationMs"}?:intent.dataString.orEmpty())
                position=resumePoint((intent.extras?.get("position") as? Number)?.toLong()?:prefs.getLong(key,0),durationMs)
                save(position)
                handler.post(monitor)
                val pixelFormat=video.allProperties.optString("pix_fmt")
                val rate=video.averageFrameRate.orEmpty().split("/").mapNotNull{it.toDoubleOrNull()}
                val fps=if(rate.size==2 && rate[1]>0)rate[0]/rate[1] else 0.0
                convert=video.codec!="h264" || (video.height?:0)>1080 || (video.width?:0)>1920 ||
                    (pixelFormat.isNotEmpty() && pixelFormat !in setOf("yuv420p","yuvj420p")) ||
                    video.allProperties.optInt("level")>41 || fps>if((video.height?:0)>720)30.1 else 60.1
                val tracks=streams.filter{it.type=="subtitle"}.map{it.track()}
                captionTracks=tracks
                val captions=getSystemService(android.view.accessibility.CaptioningManager::class.java)
                val preferred=runCatching{(captions.locale?:java.util.Locale.getDefault()).isO3Language}.getOrDefault("eng")
                sub=if(prefs.getBoolean("off",false))null else chooseCaption(tracks,
                    prefs.getString("language",preferred)?:preferred,prefs.getString("role","").orEmpty())
                copyableAudio=streams.filter{it.type=="audio" && it.codec=="aac" &&
                    it.allProperties.optString("profile")=="LC" && it.allProperties.optInt("channels") in 1..2 &&
                    it.allProperties.optInt("sample_rate") in setOf(44100,48000)}.map{it.index.toInt()}.toSet()
                val audio=streams.filter{it.type=="audio"}.map{it.track()}
                sound=(audio.firstOrNull{it.default}?:audio.firstOrNull())?.id
                panel.removeView(status)
                controls(title,"${video.height}p   •   ${video.codec.uppercase()}   •   Muted preview")
                picker("Captions",tracks,true)
                picker("Audio",audio,false)
            }
        }
    }
    private fun picker(title:String,tracks:List<Track>,cc:Boolean){
        val ids=(if(cc)listOf<Int?>(null) else emptyList())+tracks.map{it.id}
        val labels=(if(cc)listOf("Off") else emptyList())+trackNames(tracks,cc)
        val adapter=object:ArrayAdapter<String>(this,android.R.layout.simple_list_item_single_choice,labels){
            override fun areAllItemsEnabled()=false
            override fun isEnabled(position:Int)=!cc || position==0 || tracks[position-1].supported
            override fun getView(position:Int,view:View?,parent:android.view.ViewGroup):View =
                super.getView(position,view,parent).apply{
                    isEnabled=!cc || position==0 || tracks[position-1].supported
                    alpha=if(isEnabled)1f else 0.52f
                }
        }
        val b=button(title){}
        b.isEnabled=cc || tracks.isNotEmpty()
        choices.flex(b)
        if(cc)choices.addView(View(this),dp(12),1)
        b.setOnClickListener {
            val selected=ids.indexOf(if(cc)sub else sound)
            val dialog=MaterialAlertDialogBuilder(this).setTitle(title)
                .setSingleChoiceItems(adapter,selected){d,i->
                    d.dismiss()
                    if(i!=selected){
                        if(cc){
                            sub=ids[i]
                            if(previewRelay==null)preview?.selectCaption(captionTracks,sub)
                            val edit=prefs.edit().putBoolean("off",sub==null)
                            tracks.getOrNull(i-1)?.let{edit.putString("language",it.iso).putString("role",it.role)}
                            edit.apply()
                        } else sound=ids[i]
                        if(server!=null)play(current())
                    }
                }
            if(cc)dialog.setNeutralButton("Appearance and timing"){_,_->settings()}
            dialog.show()
        }
    }
    private fun ownsMedia()=server?.let { client?.mediaInfo?.contentId?.contains(it.path) }==true
    private fun current()=if(ready && !lost && ownsMedia())offset+(client?.approximateStreamPosition?:0L) else position
    private fun save(at:Long=current()){
        position=at
        if(key.isNotEmpty())prefs.edit().putLong(key,position).apply()
        setResult(RESULT_OK,Intent("com.mxtech.intent.result").putExtra("duration",durationMs.toInt()).putExtra("position",position.toInt()).putExtra("end_by","user"))
    }
    private fun cleanup(){
        ready=false
        lost=false
        job?.cancel()
        val old=server
        old?.window?.closed=true
        server=null
        if(!isDestroyed)updates.refresh()
        thread { old?.stop();old?.dir?.deleteRecursively() }
        stopService(Intent(this,Relay::class.java))
    }
    private fun play(at:Long,attempt:Int=preferredAttempt){
        if(ready && ownsMedia())client?.pause()
        val remote=client
        val host=session?.castDevice?.ipAddress
        if(remote==null||host==null){status.text="Select your Chromecast first.";return}
        cleanup()
        preview?.apply{
            pause()
            clearMediaItems()
        }
        previewRelay=null
        position=at
        offset=at
        if(cacheDir.usableSpace<128_000_000L){
            status.text="Free some storage on the phone and try again."
            return
        }
        val dir=runCatching{SessionFiles.create(noBackupFilesDir)}.getOrElse{status.text="Cannot create video buffer.";return}
        target=session?.castDevice?.deviceId
        lost=false
        activationAttempts=0
        val language=captionTracks.firstOrNull{it.id==sub}?.language?.toLanguageTag()?:"und"
        val relay=Server(dir,sub!=null,delayMs,language)
        server=relay
        updates.refresh()
        status.text="Connecting to Chromecast…"
        openRelay(host,relay){ result->
            if(server!==relay || isFinishing || isDestroyed || session?.castDevice?.deviceId!=target || client!==remote){
                if(server===relay)cleanup()
                thread {relay.stop()}
                return@openRelay
            }
            val address=result.getOrElse{
                status.text="Cannot start the TV connection (${it.javaClass.simpleName}). Tap Play to retry."
                cleanup()
                return@openRelay
            }
            stream(relay,address,remote,at,attempt)
        }
    }
    private fun stream(relay:Server,address:String,remote:com.google.android.gms.cast.framework.media.RemoteMediaClient,at:Long,attempt:Int){
        val dir=relay.dir
        startForegroundService(Intent(this,Relay::class.java))
        val plan=outputPlan(convert)
        val output=plan[attempt]
        val encoder=if(output==Output.SD)softwareEncoder else null
        status.text=if(output==null)"Preparing video…" else "Converting to ${output.height}p H.264…"
        fun fallback(reason:String){
            if(server!==relay || isDestroyed || isFinishing)return
            val restart=if(ready)current() else at
            if(attempt<plan.lastIndex){
                play(restart,attempt+1)
            }else{
                cleanup()
                preferredAttempt=0
                status.text="$reason at 480p. Reopen the stream in Stremio to refresh the link."
            }
        }
        thread(name="Playback storage"){
            while(!relay.window.closed && dir.exists()){
                relay.window.refresh()
                val low=dir.usableSpace<64_000_000L
                if(low || dir.listFiles().orEmpty().sumOf{it.length()}>440_000_000L){
                    runOnUiThread{
                        if(server===relay){
                            if(!low && output==null)fallback("Video buffer full")
                            else{
                                if(ready && ownsMedia()){save();client?.stop()}
                                cleanup()
                                status.text="Video buffer full. Free storage or choose a smaller stream."
                            }
                        }
                    }
                    break
                }
                Thread.sleep(500)
            }
        }
        val args=command(source.playback(relay),dir,sub,sound,output!=null,at,output?:Output.FULL,encoder,sound in copyableAudio && attempt==0)
        job=FFmpegKit.executeWithArgumentsAsync(args){ result->
            runOnUiThread {
                if(!ReturnCode.isSuccess(result.returnCode))fallback("Conversion failed")
            }
        }
        thread {
            val started=SystemClock.elapsedRealtime()
            while(!runCatching{relay.buffered()}.getOrDefault(false)){
                if(!dir.exists())return@thread
                if(SystemClock.elapsedRealtime()-started>60000){
                    runOnUiThread { fallback("Stream timed out") }
                    return@thread
                }
                Thread.sleep(200)
            }
            val usable=runCatching{hasVideo(dir)}.getOrDefault(false)
            runOnUiThread {
                if(server!==relay)return@runOnUiThread
                if(!usable){
                    fallback("No video frames")
                    return@runOnUiThread
                }
                val info=MediaInfo.Builder(relay.playbackUrl(address))
                    .setContentType("application/x-mpegURL").setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).build()
                remote.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(!paused).setCurrentTime(0).build()).setResultCallback {
                    if(server===relay){
                        ready=it.status.isSuccess
                        status.text=if(ready)"Connected to TV" else "TV rejected stream (${it.status.statusCode})"
                        if(!ready) {
                            if(it.status.statusCode==2100)fallback("TV rejected video") else cleanup()
                        }else{
                            if(!dragging)showPreview(relay,current())
                            preferredAttempt=attempt
                            remote.setTextTrackStyle(style())
                            server?.window?.playedMs=remote.approximateStreamPosition.coerceAtLeast(0)
                            activateCaptions(remote)
                        }
                    }
                }
            }
        }
    }
    override fun finish(){
        if(ready){save();if(ownsMedia())client?.stop()}
        super.finish()
    }
    override fun onDestroy(){
        updates.stop()
        handler.removeCallbacksAndMessages(null)
        preview?.release()
        source.stop()
        cleanup()
        super.onDestroy()
    }
}

// Android forbids even a UDP route lookup on the main thread.
internal fun openRelay(host:InetAddress,relay:Server,done:(Result<String>)->Unit){
    val main=Handler(Looper.getMainLooper())
    thread(name="Cast route"){
        val result=runCatching {
            val local=DatagramSocket().use{socket->
                socket.connect(host,8009)
                socket.localAddress
            }
            if(local.isAnyLocalAddress || local.isLoopbackAddress)throw NoRouteToHostException()
            val address=local.hostAddress ?: throw NoRouteToHostException()
            relay.start()
            address
        }
        main.post{done(result)}
    }
}


internal fun Server.previewItem():MediaItem=MediaItem.Builder()
    .setUri(playbackUrl("127.0.0.1"))
    .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
    .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
    .build()
