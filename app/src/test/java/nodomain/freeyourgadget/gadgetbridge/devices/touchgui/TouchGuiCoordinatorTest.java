/*  Copyright (C) 2026 Fastrack TouchGUI clean-room contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.devices.touchgui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.bluetooth.BluetoothDevice;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

public class TouchGuiCoordinatorTest {
    private static final UUID UUID_2760 = UUID.fromString("00002760-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_27F0 = UUID.fromString("000027f0-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_LIVE_ADV = UUID.fromString("023e27f0-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_OTHER_BLE = UUID.fromString("0000fee7-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_A2DP_SINK = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_A2DP_SRC = UUID.fromString("0000110a-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HFP = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_AVRCP = UUID.fromString("0000110e-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HSP = UUID.fromString("00001108-0000-1000-8000-00805f9b34fb");

    @Test
    public void testRejectsClassicTransport() {
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_CLASSIC, Collections.emptyList()));
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_CLASSIC, Collections.singletonList(UUID_27F0)));
    }

    @Test
    public void testAcceptsUnknownBleAndDualWithValidOrNonClassicUuids() {
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_UNKNOWN, Collections.emptyList()));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_UNKNOWN, Collections.singletonList(UUID_27F0)));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_UNKNOWN, Collections.singletonList(UUID_OTHER_BLE)));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_LE, Collections.emptyList()));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_LE, Collections.singletonList(UUID_2760)));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_LE, Collections.singletonList(UUID_27F0)));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_DUAL, Collections.singletonList(UUID_LIVE_ADV)));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_DUAL, Collections.emptyList()));
        assertTrue(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_DUAL, Arrays.asList(UUID_A2DP_SINK, UUID_27F0)));
    }

    @Test
    public void testRejectsNonMatchingNameOrClassicAudioOnlyUuids() {
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_DUAL, Collections.singletonList(UUID_A2DP_SINK)));
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_DUAL,
                Arrays.asList(UUID_A2DP_SINK, UUID_A2DP_SRC, UUID_HFP, UUID_AVRCP, UUID_HSP)));
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "FT_A9505_F5F1", BluetoothDevice.DEVICE_TYPE_UNKNOWN, Collections.singletonList(UUID_HFP)));
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                "OtherWatch", BluetoothDevice.DEVICE_TYPE_LE, Collections.singletonList(UUID_27F0)));
        assertFalse(TouchGuiCoordinator.isSupportedCandidate(
                null, BluetoothDevice.DEVICE_TYPE_LE, Collections.singletonList(UUID_27F0)));
    }
}
