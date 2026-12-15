package io.github.luckylca.bilienhance.data.media;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;

import org.junit.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertTrue;

/** Read-only platform codec inventory used to distinguish codec support from source/proxy errors. */
public final class MediaCodecCapabilityDeviceTest {
    private static final String TAG = "BiliCacheFix/CodecDeviceTest";

    @Test public void videoDecoderSupportForAvcAndHevcIsRecorded() {
        int h264Decoders = 0;
        int hevcDecoders = 0;
        int h264Hardware = 0;
        int hevcHardware = 0;
        int h264Software = 0;
        int hevcSoftware = 0;
        Set<Integer> hevcProfiles = new TreeSet<>();
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
        for (MediaCodecInfo codec : codecs) {
            if (codec.isEncoder()) continue;
            for (String type : codec.getSupportedTypes()) {
                if (!MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)
                        && !MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type)) continue;
                boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type);
                try {
                    MediaCodecInfo.CodecCapabilities capabilities =
                            codec.getCapabilitiesForType(type);
                    if (hevc) {
                        hevcDecoders++;
                        if (Build.VERSION.SDK_INT >= 29) {
                            if (codec.isHardwareAccelerated()) hevcHardware++;
                            if (codec.isSoftwareOnly()) hevcSoftware++;
                        }
                        if (capabilities.profileLevels != null) {
                            for (MediaCodecInfo.CodecProfileLevel profile
                                    : capabilities.profileLevels)
                                hevcProfiles.add(profile.profile);
                        }
                    } else {
                        h264Decoders++;
                        if (Build.VERSION.SDK_INT >= 29) {
                            if (codec.isHardwareAccelerated()) h264Hardware++;
                            if (codec.isSoftwareOnly()) h264Software++;
                        }
                    }
                } catch (RuntimeException unsupportedType) {
                    Log.w(TAG, "codecCapabilityReadSkipped error="
                            + unsupportedType.getClass().getSimpleName());
                }
            }
        }
        assertTrue("Android returned no codec inventory", codecs.length > 0);
        Log.i(TAG, "videoDecoderInventory sdk=" + Build.VERSION.SDK_INT
                + " h264Decoders=" + h264Decoders + " h264Hardware=" + h264Hardware
                + " h264Software=" + h264Software + " hevcDecoders=" + hevcDecoders
                + " hevcHardware=" + hevcHardware + " hevcSoftware=" + hevcSoftware
                + " hevcProfiles=" + hevcProfiles);
    }
}
