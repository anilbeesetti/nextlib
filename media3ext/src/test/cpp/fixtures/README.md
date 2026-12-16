`vp9.ivf` is a synthetic 24-frame, 64×48 VP9 clip for packet retry and flush regression tests.
Generate it with:

```sh
ffmpeg -f lavfi -i "testsrc2=size=64x48:rate=24:duration=1" -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -g 12 -an vp9.ivf
```

`vp9-altref.ivf` contains 72 display frames at 128×96, including six alt-ref
superframes. With frame threading and queued output, it exercises a receive
returning EAGAIN immediately after a send returned EAGAIN. Generate it in two
passes (libvpx enables alternate reference frames only in two-pass mode):

```sh
ffmpeg -f lavfi -i "testsrc2=size=128x96:rate=24:duration=3" -c:v libvpx-vp9 -deadline good -cpu-used 4 -lag-in-frames 25 -auto-alt-ref 1 -g 48 -b:v 150k -pass 1 -passlogfile /tmp/nextlib-altref -an -f null /dev/null
ffmpeg -f lavfi -i "testsrc2=size=128x96:rate=24:duration=3" -c:v libvpx-vp9 -deadline good -cpu-used 4 -lag-in-frames 25 -auto-alt-ref 1 -g 48 -b:v 150k -pass 2 -passlogfile /tmp/nextlib-altref -an vp9-altref.ivf
```
# AV1 fixtures

`av1-8bit.ivf` and `av1-10bit.ivf` contain 24 synthetic 64×64 frames at 24 fps,
including film grain. Generated with FFmpeg 7.1.5 / SVT-AV1 2.3.0:

```sh
for depth in 8 10; do
  pix=yuv420p
  [ "$depth" = 8 ] || pix=yuv420p10le
  ffmpeg -f lavfi -i 'testsrc2=size=64x64:rate=24' -frames:v 24 \
    -c:v libsvtav1 -preset 10 -crf 36 -pix_fmt "$pix" \
    -svtav1-params 'lp=2:film-grain=8' "av1-${depth}bit.ivf"
done
```

These exercise delayed output, timestamps, EOS, seeking and native frame ownership
in `FfmpegAv1DecoderTest`. No third-party media is included.

`h263.3gp` contains four synthetic blue frames for the progressive extractor
test. Generate it with:

```sh
ffmpeg -f lavfi -i 'color=blue:s=128x96:r=10:d=0.4' -c:v h263 -an h263.3gp
```

`dolby-vision-profile7.mkv` uses one second of FFmpeg `testsrc2` at 96×64 and 10 fps,
encoded with libx265 Main 10, limited-range BT.2020 non-constant luminance, and PQ.
The Matroska track carries synthetic Dolby Vision configuration version 1.0,
profile 7, level 6, and compatibility ID 6. It contains only the generated HEVC
base-layer pixels. The muxer was given mastering primaries R(35400,14600),
G(8500,39850), B(6550,2300), white(15635,16450) in units of 1/50000, mastering
luminance 0.005–1000 cd/m², MaxCLL 1000 and MaxFALL 400.

`dolby-vision-profile81.mkv` uses the same synthetic HEVC base layer, with the
Matroska Dolby Vision configuration changed to profile 8, compatibility ID 1.
To regenerate it, replace the unique hex sequence `6476634341ed9801000e3560`
in `dolby-vision-profile7.mkv` with `6476634341ed980100103510`.
It tests signaling of the HDR10-compatible base layer.

`dolby-vision-profile10.mkv` contains 12 synthetic 10-bit AV1 `testsrc2`
frames at 96×64 and 24 fps. The AV1 sequence header specifies limited-range
BT.2020, PQ, and the BT.2020 non-constant luminance matrix. The Matroska track
carries a `dvvC` configuration for Dolby Vision Profile 10, level 1, and
compatibility ID 1. The file contains the HDR10 base layer only. The test also
sets the compatibility ID to 0 to check that an incompatible base layer is rejected.

`dolby-vision-profile4.ts` contains 12 synthetic Main 10 HEVC frames at
96×64 and 24000/1001 fps without VUI color description. Its PMT carries the
legacy Dolby Vision profile 4, level 6 descriptor `b00401000837`.
It tests signaling and HEVC fallback eligibility.

```sh
ffmpeg -f lavfi -i 'testsrc2=size=96x64:rate=24000/1001' -frames:v 12 -an \
  -c:v libx265 -pix_fmt yuv420p10le -color_range tv -f mpegts synthetic.ts
```

Append the six descriptor bytes to the HEVC entry in each PMT section. Increase
the ES info length and section length by six, then recompute the MPEG-2 CRC-32.

`seek-long-gop.ts` has closed HEVC groups with keyframes four seconds apart.
It tests accurate seeks between keyframes, including near end of file:

```sh
ffmpeg -f lavfi -i 'testsrc2=size=96x64:rate=10:duration=9' -an \
  -c:v libx265 -pix_fmt yuv420p \
  -x265-params 'pools=1:log-level=error:keyint=40:min-keyint=40:scenecut=0:open-gop=0' \
  -f mpegts seek-long-gop.ts
```

`dolby-vision-profile84.mov` contains 12 synthetic full-range BT.2020 HLG
HEVC frames and a Dolby Vision profile 8, level 6, compatibility ID 4 record.
It tests Dolby Vision signaling and the HLG-compatible base layer. Encode the
video with FFmpeg 9.0.2:

```sh
ffmpeg -f lavfi -i 'testsrc2=size=96x64:rate=60000/1001' -frames:v 12 -an \
  -c:v libx265 -pix_fmt yuv420p10le -color_range pc -color_primaries bt2020 \
  -color_trc arib-std-b67 -colorspace bt2020nc -tag:v hvc1 \
  -x265-params 'pools=1:log-level=error:range=full:colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc' \
  synthetic-hlg.mov
```

Append the 32-byte `dvvC` box `00000020647676430100103540` followed by
19 zero bytes to the `hvc1` sample entry. Increase the sizes of the `hvc1`,
`stsd`, `stbl`, `minf`, `mdia`, `trak`, and `moov` boxes by 32 bytes.
The `moov` box follows the media data, so the sample offsets stay valid.

`aac-adts.ts` contains a synthetic 48 kHz AAC tone in MPEG-TS:

```sh
ffmpeg -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=0.15' \
  -c:a aac -vn -f mpegts aac-adts.ts
```

`hevc-hdr10.mp4` contains 12 synthetic frames of HEVC Main 10 at 96×64 and 24 fps.
It uses limited-range BT.2020/PQ with mastering and content light metadata in the
video bitstream. Generate it with FFmpeg 9.0.2:

```sh
ffmpeg -f lavfi -i 'testsrc2=size=96x64:rate=24:duration=0.5' -an \
  -c:v libx265 -pix_fmt yuv420p10le -color_primaries bt2020 -color_trc smpte2084 \
  -colorspace bt2020nc -tag:v hev1 \
  -x265-params 'pools=1:log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:master-display=G(8500,39850)B(6550,2300)R(35400,14600)WP(15635,16450)L(10000000,50):max-cll=1000,400:repeat-headers=1' \
  hevc-hdr10.mp4
```

`hevc-hdr10-full-range.mov` uses 12 full-range BT.2020/PQ frames with an
`hvc1` sample entry. Generate it with FFmpeg 9.0.2:

```sh
ffmpeg -f lavfi -i 'testsrc2=size=96x64:rate=60000/1001' -frames:v 12 -an \
  -c:v libx265 -pix_fmt yuv420p10le -color_range pc -color_primaries bt2020 \
  -color_trc smpte2084 -colorspace bt2020nc -tag:v hvc1 \
  -x265-params 'pools=1:log-level=error:range=full:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc' \
  hevc-hdr10-full-range.mov
```

`truehd-laced.mka` contains 300 ms of a generated 440 Hz sine wave encoded as
48 kHz TrueHD. It was muxed into three Matroska SimpleBlocks with Xiph lacing
of 120 access units each, anchored at 0, 100, and 200 ms. There are no per-frame
timestamps within each lace.

`mpeg2-top.m2v`, `mpeg2-bottom.m2v`, and `mpeg2-progressive.m2v` are single-frame
synthetic packets for the YUV field-order test. Low-delay encoding lets the
decoder return each frame before end of stream.

```sh
for field in top bottom; do
  ffmpeg -f lavfi -i 'testsrc2=size=32x32:rate=50' -vf "tinterlace=interleave_$field" \
    -frames:v 1 -c:v mpeg2video -g 1 -flags +ildct+ilme+low_delay -f mpeg2video "mpeg2-$field.m2v"
done
ffmpeg -f lavfi -i 'testsrc2=size=32x32:rate=25' -frames:v 1 -c:v mpeg2video \
  -g 1 -flags +low_delay -f mpeg2video mpeg2-progressive.m2v
```
