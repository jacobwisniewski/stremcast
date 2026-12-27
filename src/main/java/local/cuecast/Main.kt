package local.cuecast

import android.app.*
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

class Main:AppCompatActivity(){
    private lateinit var status:TextView
    private lateinit var panel:LinearLayout
    private var server:Server?=null
    private var job:FFmpegSession?=null
    private var sub:Int?=null
    private var sound:Int?=null
    private var convert=false
    private var ready=false
    private var offset=0L
    private var position=0L
    private val prefs by lazy { getSharedPreferences("player",MODE_PRIVATE) }
    private var durationMs=0L
    private var key=""
    private var delayMs=0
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
                            paused=remote.isPaused
                            if(remote.isPlaying || paused){
                                save()
                                status.text=(if(paused)"Paused" else "Playing")+" • ${position/60000}m ${position/1000%60}s"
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
        AlertDialog.Builder(this).setTitle("Captions").setItems(items){_,i->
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
            AlertDialog.Builder(this).setTitle(items[i]).setSingleChoiceItems(options,selected){d,j->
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
    private val source by lazy { Source(intent.dataString.orEmpty()) }
    private val url get()=source.link
    private val session get()=CastContext.getSharedInstance(this).sessionManager.currentCastSession
    private val client get()=session?.remoteMediaClient
    private fun button(title:String,action:()->Unit):Button {
        val b=Button(this)
        b.text=title
        b.isAllCaps=false
        b.setOnClickListener{ action() }
        panel.addView(b)
        return b
    }
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        panel=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(54,100,54,100)}
        setContentView(ScrollView(this).apply{addView(panel)})
        panel.addView(TextView(this).apply{text="Stremcast";textSize=32f})
        status=TextView(this).apply{textSize=17f;setPadding(0,36,0,36)}
        panel.addView(status)
        if(intent.data?.scheme !in listOf("https","http")){
            status.text="In Stremio, open a video with an external player and select Stremcast."
            return
        }
        source.start()
        val route=MediaRouteButton(this)
        CastButtonFactory.setUpMediaRouteButton(this,route)
        panel.addView(route)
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
                handler.post(monitor)
                convert=video.codec!="h264" || (video.height?:0)>1080 || (video.width?:0)>1920
                val tracks=streams.filter{it.type=="subtitle" && it.codec in listOf("subrip","ass","ssa","webvtt","mov_text","text")}
                sub=if(prefs.getBoolean("off",false))null else (tracks.firstOrNull{it.tags?.optString("language")=="eng"}?:tracks.firstOrNull())?.index?.toInt()
                status.text="${video.codec} • ${video.height}p • ${tracks.size} text tracks"+if(convert)" • Convert to H.264" else ""
                button(if(position>0)"Resume at ${position/60000}m ${position/1000%60}s" else "Cast to selected TV"){play(position)}
                if(position>0)button("Start from beginning"){play(0)}
                picker("CC",tracks,true)
                button("Caption appearance and delay"){settings()}
                picker("Audio",streams.filter{it.type=="audio"},false)
                button("Pause / Resume"){
                    if(ready && ownsMedia())client?.let { paused=it.isPlaying; if(paused){save();it.pause()}else it.play() }
                }
                button("Back 10 seconds"){play((current()-10000).coerceAtLeast(0))}
                button("Forward 30 seconds"){play(current()+30000)}
                button("Stop and return"){finish()}
            }
        }
    }
    private fun picker(title:String,tracks:List<StreamInformation>,cc:Boolean){
        val ids=listOf<Int?>(null)+tracks.map{it.index.toInt()}
        val labels=listOf(if(cc)"Off" else "Default")+tracks.map{
            listOf("#${it.index}",it.tags?.optString("language"),it.tags?.optString("title")).filterNot{v->v.isNullOrBlank()}.joinToString(" ")
        }
        val selected=ids.indexOf(if(cc)sub else sound)
        val b=button("$title   ·   ${labels[selected]}"){}
        b.setOnClickListener {
            AlertDialog.Builder(this).setTitle(title).setItems(labels.toTypedArray()){_,i->
                if(cc){sub=ids[i];prefs.edit().putBoolean("off",sub==null).apply()} else sound=ids[i]
                b.text="$title   ·   ${labels[i]}"
                if(server!=null)play(current())
            }.show()
        }
    }
    private fun ownsMedia()=server?.let { client?.mediaInfo?.contentId?.contains(it.path) }==true
    private fun current()=if(ready && !lost && ownsMedia())offset+(client?.approximateStreamPosition?:0L) else position
    private fun save(){
        position=current()
        if(key.isNotEmpty())prefs.edit().putLong(key,position).apply()
        setResult(RESULT_OK,Intent("com.mxtech.intent.result").putExtra("duration",durationMs.toInt()).putExtra("position",position.toInt()).putExtra("end_by","user"))
    }
    private fun cleanup(){
        ready=false
        lost=false
        job?.cancel()
        val old=server
        server=null
        thread { old?.stop();old?.dir?.deleteRecursively() }
        stopService(Intent(this,Relay::class.java))
    }
    private fun play(at:Long,attempt:Int=0){
        val remote=client
        val host=session?.castDevice?.ipAddress
        if(remote==null||host==null){status.text="Select your Chromecast first.";return}
        val address=runCatching{DatagramSocket().use{it.connect(host,8009);it.localAddress.hostAddress}}.getOrNull()
        if(address==null){status.text="Check your Wi-Fi connection.";return}
        cleanup()
        position=at
        offset=at
        val dir=kotlin.io.path.createTempDirectory(cacheDir.toPath(),"cast").toFile()
        target=session?.castDevice?.deviceId
        lost=false
        val relay=Server(dir,sub!=null,delayMs)
        server=relay
        relay.start()
        startForegroundService(Intent(this,Relay::class.java))
        status.text=if(attempt==0)"Preparing video…" else "Retrying video conversion ($attempt/$MAX_RETRIES)…"
        job=FFmpegKit.executeWithArgumentsAsync(command(url,dir,sub,sound,convert,at)){ result->
            runOnUiThread {
                if(server===relay && !ReturnCode.isSuccess(result.returnCode)){
                    status.text="Stream conversion failed. Try a 1080p H.264 source."
                    cleanup()
                }
            }
        }
        thread {
            val started=SystemClock.elapsedRealtime()
            while(!File(dir,"stream.m3u8").exists() || (relay.captions && !File(dir,"stream_vtt.m3u8").exists())){
                if(!dir.exists())return@thread
                if(SystemClock.elapsedRealtime()-started>60000){
                    runOnUiThread { if(server===relay){status.text="Stream timed out. Tap Cast to retry.";cleanup()} }
                    return@thread
                }
                Thread.sleep(200)
            }
            val usable=!convert || hasVideo(dir)
            runOnUiThread {
                if(server!==relay)return@runOnUiThread
                if(!usable){
                    if(attempt<MAX_RETRIES)play(at,attempt+1)
                    else {
                        cleanup()
                        status.text="The encoder produced no usable video. Select a 1080p H.264 stream."
                    }
                    return@runOnUiThread
                }
                val info=MediaInfo.Builder("http://$address:${relay.listeningPort}${relay.path}master.m3u8")
                    .setContentType("application/x-mpegURL").setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).build()
                remote.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(!paused).setCurrentTime(0).build()).setResultCallback {
                    if(server===relay){
                        ready=it.status.isSuccess
                        status.text=if(ready)"Connected to TV" else "TV rejected stream (${it.status.statusCode})"
                        if(!ready)cleanup() else remote.setTextTrackStyle(style())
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
        handler.removeCallbacksAndMessages(null)
        source.stop()
        cleanup()
        super.onDestroy()
    }
}
