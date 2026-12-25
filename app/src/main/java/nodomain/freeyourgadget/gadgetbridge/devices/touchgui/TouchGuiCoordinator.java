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

import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.ScanFilter;
import android.os.ParcelUuid;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.devices.AbstractBLEDeviceCoordinator;
import nodomain.freeyourgadget.gadgetbridge.devices.SampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceCandidate;
import nodomain.freeyourgadget.gadgetbridge.service.DeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.touchgui.TouchGuiDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.touchgui.TouchGuiProtocol;

public class TouchGuiCoordinator extends AbstractBLEDeviceCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(TouchGuiCoordinator.class);
    private static final Pattern SUPPORTED_NAME = Pattern.compile("^FT_A9505.*");
    private static final long BT_BASE_UUID_LSB = 0x800000805F9B34FBL;
    private static final long BT_BASE_UUID_MSB_MASK = 0x00000000FFFFFFFFL;
    private static final long BT_BASE_UUID_MSB_SUFFIX = 0x0000000000001000L;
    // Classic Bluetooth audio/hands-free/AV profile 16-bit UUIDs (BR/EDR calling interface)
    private static final Set<Long> CLASSIC_AUDIO_UUIDS = new HashSet<>(Arrays.asList(
            0x1108L, // HSP
            0x110AL, // A2DP Audio Source
            0x110BL, // A2DP Audio Sink
            0x110CL, // AVRCP Remote Control Target
            0x110DL, // Advanced Audio Distribution
            0x110EL, // AVRCP Remote Control
            0x110FL, // AVRCP Controller
            0x1112L, // HSP AG
            0x111EL, // HFP Hands-Free
            0x111FL  // HFP AG
    ));

    @Override
    protected Pattern getSupportedDeviceName() {
        return SUPPORTED_NAME;
    }

    @Override
    public boolean supports(@NonNull final GBDeviceCandidate candidate) {
        final String name = candidate.getName();
        final BluetoothDevice device = candidate.getDevice();
        if (device == null) {
            return false;
        }
        final ParcelUuid[] parcelUuids = candidate.getServiceUuids();
        final List<UUID> serviceUuids = new ArrayList<>(parcelUuids != null ? parcelUuids.length : 0);
        if (parcelUuids != null) {
            for (final ParcelUuid parcelUuid : parcelUuids) {
                if (parcelUuid != null && parcelUuid.getUuid() != null) {
                    serviceUuids.add(parcelUuid.getUuid());
                }
            }
        }
        final int btType = device.getType();
        final boolean supported = isSupportedCandidate(name, btType, serviceUuids);
        if (name != null && SUPPORTED_NAME.matcher(name).matches()) {
            LOG.info("TouchGUI candidate: name={}, addr={}, type={}, uuids={}, supported={}",
                    name, candidate.getMacAddress(), btType, serviceUuids, supported);
        }
        return supported;
    }

    static boolean isSupportedCandidate(@Nullable final String name,
                                        final int btDeviceType,
                                        @Nullable final Collection<UUID> serviceUuids) {
        if (name == null || !SUPPORTED_NAME.matcher(name).matches()) {
            return false;
        }
        // Reject only BR/EDR Classic transport; allow DEVICE_TYPE_LE, DEVICE_TYPE_DUAL, and
        // DEVICE_TYPE_UNKNOWN (Android BLE scans often report 0 before caching remote properties).
        if (btDeviceType == BluetoothDevice.DEVICE_TYPE_CLASSIC) {
            return false;
        }
        if (serviceUuids != null && !serviceUuids.isEmpty()) {
            boolean allClassicAudio = true;
            for (final UUID uuid : serviceUuids) {
                if (uuid == null) {
                    continue;
                }
                if (isTouchGuiServiceUuid(uuid)) {
                    return true;
                }
                if (!isClassicAudioUuid(uuid)) {
                    allClassicAudio = false;
                }
            }
            return !allClassicAudio;
        }
        return true;
    }

    static boolean isTouchGuiServiceUuid(@NonNull final UUID uuid) {
        final long shortUuid = extractBaseShortUuid(uuid);
        // FT_A9505_F5F1 advertises 023e27f0-0000-1000-8000-00805f9b34fb (productId 0x023E + 0x27F0)
        // while GATT exposes 00002760-... / 000027f0-....
        return shortUuid == 0x2760L || shortUuid == 0x27F0L;
    }

    static boolean isClassicAudioUuid(@NonNull final UUID uuid) {
        return CLASSIC_AUDIO_UUIDS.contains(extractBaseShortUuid(uuid));
    }

    private static long extractBaseShortUuid(@NonNull final UUID uuid) {
        if (uuid.getLeastSignificantBits() != BT_BASE_UUID_LSB) {
            return -1L;
        }
        final long msb = uuid.getMostSignificantBits();
        if ((msb & BT_BASE_UUID_MSB_MASK) != BT_BASE_UUID_MSB_SUFFIX) {
            return -1L;
        }
        return (msb >>> 32) & 0xFFFFL;
    }

    @NonNull
    @Override
    public Collection<? extends ScanFilter> createBLEScanFilters() {
        return Arrays.asList(
                new ScanFilter.Builder().setServiceUuid(new ParcelUuid(TouchGuiProtocol.UUID_SERVICE_TOUCHGUI)).build(),
                new ScanFilter.Builder().setServiceUuid(new ParcelUuid(TouchGuiProtocol.UUID_SERVICE_AUX)).build()
        );
    }

    @Override
    public String getManufacturer() {
        return "Fastrack";
    }

    @Override
    public int getDeviceNameResource() {
        return R.string.devicetype_fastrack_touchgui;
    }

    @Override
    @DrawableRes
    public int getDefaultIconResource() {
        return R.drawable.ic_device_default;
    }

    @Override
    public DeviceKind getDeviceKind(@NonNull final GBDevice device) {
        return DeviceKind.WATCH;
    }

    @Override
    public int getBondingStyle() {
        return BONDING_STYLE_NONE;
    }

    @NonNull
    @Override
    public DeviceSupport createDeviceSupport(@NonNull final GBDevice device) {
        return new TouchGuiDeviceSupport();
    }

    @Override
    public boolean supportsDataFetching(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsActivityTracking(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsFindDevice(@NonNull final GBDevice device) {
        // fastrack.apk contains no TGFindWatchCommand (only TGStopFindPhoneCommand 06 07).
        return false;
    }

    @Override
    public boolean supportsAppNotifications(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsPhoneCalls(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsMusicInfo(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public SampleProvider<? extends ActivitySample> getSampleProvider(@NonNull final GBDevice device,
                                                                      @NonNull final DaoSession session) {
        return new TouchGuiActivitySampleProvider(device, session);
    }

    @Override
    public boolean supportsStepCounter(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsActiveCalories(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsActivityDistance(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsHeartRateMeasurement(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsSleepMeasurement(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsRemSleep(@NonNull final GBDevice device) {
        return true;
    }

    @Override
    public boolean supportsAwakeSleep(@NonNull final GBDevice device) {
        return true;
    }
}
