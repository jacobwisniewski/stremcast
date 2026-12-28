package local.cuecast

import androidx.media3.common.*
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.FFprobeKit
import com.google.android.gms.cast.MediaTrack
import java.io.File
import java.util.concurrent.*
import org.junit.Test

class CaptionTest {
    @Test fun castIds(){
        val text=MediaTrack.Builder(83,MediaTrack.TYPE_TEXT).setName("Captions").build()
        val tracks=listOf(text)
        check(captionSelection(tracks,longArrayOf(5))!!.contentEquals(longArrayOf(5,83)))
        check(captionSelection(tracks,longArrayOf(5,83))==null)
        check(captionSelection(emptyList(),longArrayOf())==null)
    }
    @Test fun switchPreview(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val file=File(inst.targetContext.cacheDir,"preview.mkv")
        inst.context.assets.open("tracks.mkv").use{input->file.outputStream().use{input.copyTo(it)}}
        val subs=FFprobeKit.getMediaInformation(file.path).mediaInformation!!.streams.filter{it.type=="subtitle"}.map{it.track()}
        val cues=LinkedBlockingQueue<String>()
        lateinit var player:ExoPlayer
        var selected:Int?=subs.first().id
        inst.runOnMainSync {
            player=ExoPlayer.Builder(inst.targetContext).build()
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).build()
            player.addListener(object:Player.Listener{
                override fun onTracksChanged(tracks:Tracks){player.selectCaption(subs,selected)}
                override fun onCues(group:CueGroup){group.cues.forEach{cues.offer(it.text.toString())}}
            })
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
            player.prepare()
            player.play()
        }
        try{
            check(cues.poll(8,TimeUnit.SECONDS)=="Hello")
            inst.runOnMainSync{
                selected=subs.first{it.sdh}.id
                cues.clear()
                player.selectCaption(subs,selected)
                player.seekTo(0)
            }
            check(cues.poll(8,TimeUnit.SECONDS)=="[Door opens]")
            inst.runOnMainSync{
                selected=null
                player.selectCaption(subs,null)
                check(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            }
        }finally{inst.runOnMainSync{player.release()};file.delete()}
    }
}
