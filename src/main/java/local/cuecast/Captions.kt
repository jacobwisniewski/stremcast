package local.cuecast

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import com.google.android.gms.cast.MediaTrack

// FFprobe indexes all streams. Media3 groups the subtitle streams separately.
internal fun Player.selectCaption(tracks:List<Track>,id:Int?){
    val groups=currentTracks.groups.filter{it.type==C.TRACK_TYPE_TEXT}
    val mapped=if(groups.size==tracks.size)tracks else tracks.filter{it.supported}
    val group=groups.getOrNull(mapped.indexOfFirst{it.id==id})?.takeIf{it.isTrackSupported(0)}
    val parameters=trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,group==null)
    if(group!=null)parameters.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup,0))
    val next=parameters.build()
    if(next!=trackSelectionParameters)trackSelectionParameters=next
}

// The relay only includes the selected subtitle. Cast assigns its own IDs after loading HLS.
internal fun captionSelection(tracks:List<MediaTrack>,active:LongArray):LongArray?{
    val text=tracks.filter{it.type==MediaTrack.TYPE_TEXT}
    val caption=text.firstOrNull()?:return null
    if(caption.id in active)return null
    return (active.filter{key->text.none{it.id==key}}+caption.id).toLongArray()
}
