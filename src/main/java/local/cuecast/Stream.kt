package local.cuecast

import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.util.UUID

enum class Output(val width:Int,val height:Int,val bitrate:String){
    FULL(1920,1080,"5M"), HD(1280,720,"3M"), SD(848,480,"1500k")
}

fun outputPlan(convert:Boolean):List<Output?> =
    if(convert)Output.entries else listOf(null)+Output.entries

fun command(url:String, dir:File, sub:Int?, audio:Int?, convert:Boolean, start:Long,
            output:Output=Output.FULL,encoder:String?=null,copyAudio:Boolean=false,buffered:Boolean=true):Array<String> {
    val args=mutableListOf("-nostdin","-loglevel","error","-protocol_whitelist","http,https,tls,tcp")
    // Even a zero seek can discard the first keyframe on an HTTP Matroska stream.
    if(start>0)args+=listOf("-ss",(start/1000.0).toString())
    args+="-re"
    if(buffered)args+=listOf("-readrate_initial_burst","16","-readrate_catchup","1.5")
    args+=listOf("-i",url,"-map","0:v:0","-map",audio?.let{"0:$it"}?:"0:a:0?")
    if(sub!=null) args+=listOf("-map","0:$sub","-c:s","webvtt")
    if(convert) {
        val size="${output.width}:${output.height}"
        // Give MediaCodec a standard frame while preserving the picture's aspect ratio.
        val filter="scale=$size:force_original_aspect_ratio=decrease:force_divisible_by=2,"+
            "pad=$size:(ow-iw)/2:(oh-ih)/2,setsar=1,format=yuv420p"
        args+=listOf("-vf",filter,"-c:v","h264_mediacodec","-b:v",output.bitrate,"-g","60","-fpsmax","30")
        if(encoder!=null)args+=listOf("-codec_name",encoder)
    }
    else args+=listOf("-c:v","copy")
    args+=if(copyAudio)listOf("-c:a","copy") else listOf("-c:a","aac","-ac","2")
    // Sparse captions can keep seconds of video queued in the muxer.
    if(sub!=null)args+=listOf("-max_interleave_delta","4000000")
    args+=listOf("-f","hls","-hls_time","4","-hls_list_size","10","-hls_delete_threshold","2","-hls_flags","temp_file+delete_segments",File(dir,"stream.m3u8").path)
    return args.toTypedArray()
}

class Server(val dir:File,val captions:Boolean,val delayMs:Int=0,language:String="und"):NanoHTTPD(0) {
    val window=PlaybackWindow(dir)
    override fun stop(){window.closed=true;super.stop()}
    private val tag=language.takeIf{it.matches(Regex("[A-Za-z0-9-]{1,40}"))}?:"und"
    val path="/"+UUID.randomUUID()+"/"
    fun playbackUrl(host:String)="http://$host:$listeningPort${path}master.m3u8"

    // Wait for two complete segments unless the stream ends first.
    fun buffered():Boolean {
        val list=File(dir,"stream.m3u8")
        if(!list.isFile || (captions && !File(dir,"stream_vtt.m3u8").isFile))return false
        return File(dir,"stream1.ts").isFile || list.readText().contains("#EXT-X-ENDLIST")
    }
    override fun serve(s:IHTTPSession):Response {
        val name=s.uri.removePrefix(path)
        if(!s.uri.startsWith(path)||!name.matches(Regex("master.m3u8|stream(_vtt)?\\.m3u8|stream[0-9]+\\.(ts|vtt)")))
            return newFixedLengthResponse(Response.Status.NOT_FOUND,"text/plain","Missing")
        val mime="application/vnd.apple.mpegurl"
        val file=File(dir,name)
        val response=when {
            s.method==Method.OPTIONS -> newFixedLengthResponse("")
            name=="master.m3u8" -> {
                val track=if(captions) "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"cc\",NAME=\"Captions\",LANGUAGE=\"$tag\",DEFAULT=YES,AUTOSELECT=YES,FORCED=NO,URI=\"stream_vtt.m3u8\"\n" else ""
                val group=if(captions) ",SUBTITLES=\"cc\"" else ""
                newFixedLengthResponse(Response.Status.OK,mime,"#EXTM3U\n${track}#EXT-X-STREAM-INF:BANDWIDTH=8000000$group\nstream.m3u8\n")
            }
            !file.isFile -> newFixedLengthResponse(Response.Status.NOT_FOUND,"text/plain","Missing")
            name.endsWith(".vtt") -> newFixedLengthResponse(Response.Status.OK,"text/vtt",file.readText().replaceFirst("WEBVTT","WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:${captionClock(delayMs)}"))
            // The relay already starts at the requested movie position. A live-edge
            // start can skip the first segment when the input fills the buffer quickly.
            name.endsWith(".m3u8") -> newFixedLengthResponse(Response.Status.OK,mime,
                file.readText().replaceFirst("#EXTM3U","#EXTM3U\n#EXT-X-START:TIME-OFFSET=0"))
            else -> newFixedLengthResponse(Response.Status.OK,"video/mp2t",file.inputStream(),file.length())
        }
        response.addHeader("Access-Control-Allow-Origin","*")
        response.addHeader("Access-Control-Allow-Headers","Range,Content-Type")
        response.addHeader("Cache-Control","no-store")
        return response
    }
}

// Android handles TLS and certificate validation. Only the local decoder can read this URL.
class Source(private val upstream:String,private val openLocal:(()->java.io.InputStream?)?=null):NanoHTTPD("127.0.0.1",0) {
    private val key="/"+UUID.randomUUID()
    @Volatile private var active:Server?=null
    fun playback(relay:Server):String{
        active=relay
        return "$link?cast=${relay.path.trim('/')}"
    }
    val link get()="http://127.0.0.1:$listeningPort$key"
    override fun serve(s:IHTTPSession):Response {
        if(s.uri!=key)return newFixedLengthResponse(Response.Status.NOT_FOUND,"text/plain","Missing")
        val relay=active?.takeIf{s.queryParameterString=="cast=${it.path.trim('/')}"}
        fun paced(input:java.io.InputStream)=relay?.window?.pace(input)?:input
        return try {
            if(upstream.startsWith("content:") || upstream.startsWith("file:")){
                val input=openLocal?.invoke() ?: throw java.io.IOException()
                return newChunkedResponse(Response.Status.OK,"application/octet-stream",paced(input))
            }
            val c=connectVideo(upstream,s.headers["range"])
            val code=c.responseCode
            if(code!=200 && code!=206){
                c.disconnect()
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,"text/plain","Source unavailable")
            }
            val status=if(code==206)Response.Status.PARTIAL_CONTENT else Response.Status.OK
            val length=c.contentLengthLong
            val body=paced(RecoveringBody(upstream,c))
            val r=if(length>=0)newFixedLengthResponse(status,c.contentType,body,length)
                else newChunkedResponse(status,c.contentType,body)
            r.closeConnection(true)
            for(h in listOf("Accept-Ranges","Content-Range")) c.getHeaderField(h)?.let{r.addHeader(h,it)}
            r
        }catch(e:SecurityException){newFixedLengthResponse(Response.Status.FORBIDDEN,"text/plain","Access denied")}catch(e:java.io.IOException){newFixedLengthResponse(Response.Status.INTERNAL_ERROR,"text/plain","Read failed")}
    }
}

// MPEG-TS starts at 1.4 seconds. The 90 kHz clock wraps at 33 bits.
fun captionClock(delayMs:Int)=(126000L+90L*delayMs) and 0x1ffffffffL

fun resumePoint(saved:Long,duration:Long):Long =
    if(saved<0 || (duration>0 && saved>=duration-2000)) 0 else saved

fun progressKey(identity:String)=java.util.UUID.nameUUIDFromBytes(identity.toByteArray()).toString()

enum class LinkAction { WAIT, TRACK, RELOAD, LEAVE }
fun linkAction(connected:Boolean,sameTv:Boolean,ours:Boolean,lost:Boolean,busy:Boolean)=when {
    !connected -> LinkAction.WAIT
    !sameTv -> LinkAction.LEAVE
    ours -> LinkAction.TRACK
    busy -> LinkAction.LEAVE
    lost -> LinkAction.RELOAD
    else -> LinkAction.WAIT
}

fun clockText(ms:Long):String {
    val s=ms.coerceAtLeast(0)/1000
    return if(s>=3600)"%d:%02d:%02d".format(s/3600,s/60%60,s%60)
        else "%d:%02d".format(s/60,s%60)
}
