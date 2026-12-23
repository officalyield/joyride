package inc.`fun`.joyride.live

import android.media.AudioDeviceInfo
import inc.`fun`.joyride.skydive.AudioRoutePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRouterPolicyTest {
    @Test fun forcesSpeakerWhenOnlyBuiltInDevicesAvailable() {
        val builtIn = listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertTrue(AudioRoutePolicy.shouldForceSpeaker(builtIn))
        assertTrue(AudioRoutePolicy.shouldForceSpeaker(emptyList()))
    }

    @Test fun respectsConnectedBluetoothWiredAndUsbHeadsets() {
        val headsets = listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )
        for (headset in headsets) {
            assertTrue("headset $headset must be detected", AudioRoutePolicy.isExternalHeadset(headset))
            assertFalse(
                "must not override connected headset $headset",
                AudioRoutePolicy.shouldForceSpeaker(
                    listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, headset),
                ),
            )
        }
    }
}
