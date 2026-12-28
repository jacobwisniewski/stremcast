"""Accelerated HLS packaging test. Each run uses a fresh temporary directory."""
import argparse, pathlib, subprocess, tempfile, time, os

parser = argparse.ArgumentParser()
parser.add_argument('seconds', type=int, choices=[1800,10800])
args = parser.parse_args()
for mode in ['event','window']:
    with tempfile.TemporaryDirectory() as root:
        path = pathlib.Path(root)
        options = ['-hls_playlist_type','event','-hls_flags','temp_file'] if mode == 'event' else [
            '-hls_list_size','10','-hls_delete_threshold','2','-hls_flags','temp_file+delete_segments']
        start = time.monotonic()
        subprocess.run([os.getenv('FFMPEG','ffmpeg'),'-v','error','-stream_loop','-1','-i',
            'src/androidTest/assets/stall.mkv','-t',str(args.seconds),'-map','0:v','-map','0:a','-map','0:s',
            '-c','copy','-c:s','webvtt','-max_interleave_delta','4000000','-f','hls','-hls_time','4',
            *options,str(path/'stream.m3u8')],check=True)
        elapsed = time.monotonic()-start
        size = sum(f.stat().st_size for f in path.iterdir())
        print(args.seconds,mode,round(elapsed,2),size,len(list(path.glob('*.ts'))),len(list(path.glob('*.vtt'))),flush=True)
        for name in ['stream','stream_vtt']:
            playlist = (path/(name+'.m3u8')).read_text()
            assert '#EXT-X-ENDLIST' in playlist
            for line in playlist.splitlines():
                if line and not line.startswith('#'):
                    assert (path/line).is_file()
        if mode=='window':
            assert size<500_000_000 and len(list(path.glob('*.ts'))) <= 12
            assert len(list(path.glob('*.vtt'))) <= 12
