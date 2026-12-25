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
package nodomain.freeyourgadget.gadgetbridge.service.devices.touchgui;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothProfile;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Deque;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventBatteryInfo;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo;
import nodomain.freeyourgadget.gadgetbridge.devices.GenericHeartRateSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.GenericSleepStageSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.VeryFitStepsSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericHeartRateSample;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.entities.VeryFitStepsSample;
import java.time.LocalDate;

import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityUser;
import nodomain.freeyourgadget.gadgetbridge.model.BatteryState;
import nodomain.freeyourgadget.gadgetbridge.model.CallSpec;
import nodomain.freeyourgadget.gadgetbridge.model.MusicSpec;
import nodomain.freeyourgadget.gadgetbridge.model.MusicStateSpec;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.service.btle.AbstractBTLEDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.btle.AbstractBTLESingleDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.btle.GattService;
import nodomain.freeyourgadget.gadgetbridge.service.btle.TransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

/**
 * Clean-room BLE device support for Fastrack TouchGUI smartwatches (e.g. FT_A9505_F5F1).
 *
 * <p>Characteristic routing follows touchgui_protocol.md:
 * <ul>
 *     <li>V1 control/bind/time/battery/call commands use {@code 0x27F1} (fallback {@code 0x2761}).</li>
 *     <li>V2 framed commands (app notifications {@code 0x000B}) and health sync ({@code 0x08 *})
 *         use {@code 0x27F6} (fallback {@code 0x2761}).</li>
 *     <li>Notifications are enabled and logged on {@code 0x2762}, {@code 0x2763}, {@code 0x2764},
 *         {@code 0x27F2}, and {@code 0x27F7} when present.</li>
 * </ul>
 */
public class TouchGuiDeviceSupport extends AbstractBTLESingleDeviceSupport {
    private static final Logger LOG = LoggerFactory.getLogger(TouchGuiDeviceSupport.class);

    private static final UUID[] NOTIFY_CHARACTERISTICS = new UUID[]{
            TouchGuiProtocol.UUID_CHAR_PRIMARY_RX,       // 0x2762
            TouchGuiProtocol.UUID_CHAR_SECONDARY_BIDIR,  // 0x2763
            TouchGuiProtocol.UUID_CHAR_SECONDARY_RX,     // 0x2764
            TouchGuiProtocol.UUID_CHAR_AUX_V1_RX,        // 0x27F2
            TouchGuiProtocol.UUID_CHAR_AUX_V2_RX,        // 0x27F7
    };

    private static final int DEFAULT_APP_NOTIFICATION_ICON = 0x80;
    private static final int DEFAULT_AUTO_HR_INTERVAL_MIN = 10;
    private static final long HEALTH_SYNC_TIMEOUT_MS = 15_000L;
    private static final long HANDSHAKE_TIMEOUT_MS = 15_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    private final Object healthLock = new Object();
    private final AtomicInteger v2SeqId = new AtomicInteger(1);

    @Nullable
    private volatile TouchGuiProtocol.DeviceInfo deviceInfo;
    @Nullable
    private byte[] caps09;
    private volatile boolean invertNotificationText;
    private volatile boolean singlePacketCall;
    private volatile boolean healthSyncActive;
    private volatile boolean handshakeComplete;
    private volatile boolean autoHrDisabledExplicitly;
    private final Deque<byte[]> pendingHealthCommands = new ArrayDeque<>();
    private int pendingArchivedStepDays;
    private int pendingArchivedSleepDays;
    private int pendingArchivedHrDays;
    @Nullable
    private byte[] currentHealthCommand;
    @Nullable
    private TouchGuiProtocol.StepHeader activeStepHeader;
    private final List<TouchGuiProtocol.StepSlot> activeStepSlots = new ArrayList<>();
    @Nullable
    private TouchGuiProtocol.SleepHeader activeSleepHeader;
    private final List<TouchGuiProtocol.SleepStage> activeSleepStages = new ArrayList<>();
    @Nullable
    private TouchGuiProtocol.HrHeader activeHrHeader;
    private final List<TouchGuiProtocol.HrEntry> activeHrEntries = new ArrayList<>();
    @Nullable
    private volatile String lastMusicTitle;
    private volatile boolean lastMusicPlaying;

    private final Runnable healthTimeoutRunnable = () -> {
        synchronized (healthLock) {
            if (!healthSyncActive) {
                return;
            }
            LOG.warn("TouchGUI health sync timed out waiting for 08 EE; flushing partial data and resetting state");
        }
        finishHealthSync();
    };

    private final Runnable handshakeTimeoutRunnable = () -> {
        if (!handshakeComplete && getDevice().getState() == GBDevice.State.INITIALIZING) {
            LOG.warn("TouchGUI handshake timed out in INITIALIZING (deviceInfoPresent={}); marking INITIALIZED so connection is usable",
                    deviceInfo != null);
            handshakeComplete = true;
            final TransactionBuilder builder = createTransactionBuilder("TouchGUI handshake timeout finalize");
            builder.setDeviceState(GBDevice.State.INITIALIZED);
            builder.queue();
        }
    };

    public TouchGuiDeviceSupport() {
        super(LOG);
        addSupportedService(GattService.SERVICE_GAP.uuid);
        addSupportedService(GattService.SERVICE_GATT.uuid);
        addSupportedService(TouchGuiProtocol.UUID_SERVICE_TOUCHGUI);
        addSupportedService(TouchGuiProtocol.UUID_SERVICE_AUX);
    }

    @Override
    public boolean useAutoConnect() {
        return true;
    }

    @Override
    public boolean getImplicitCallbackModify() {
        return false;
    }

    @Override
    public boolean getSendWriteRequestResponse() {
        return false;
    }

    @Override
    @NonNull
    protected TransactionBuilder initializeDevice(@NonNull final TransactionBuilder builder) {
        mainHandler.removeCallbacks(healthTimeoutRunnable);
        mainHandler.removeCallbacks(handshakeTimeoutRunnable);
        deviceInfo = null;
        caps09 = null;
        invertNotificationText = false;
        singlePacketCall = false;
        handshakeComplete = false;
        v2SeqId.set(1);
        synchronized (healthLock) {
            healthSyncActive = false;
            pendingHealthCommands.clear();
            resetActiveHealthBuffersLocked();
        }
        lastMusicTitle = null;
        lastMusicPlaying = false;

        builder.setDeviceState(GBDevice.State.INITIALIZING);
        builder.requestMtu(TouchGuiProtocol.TARGET_MTU);

        for (final UUID notifyUuid : NOTIFY_CHARACTERISTICS) {
            final BluetoothGattCharacteristic notifyChar = getCharacteristic(notifyUuid);
            if (notifyChar != null) {
                builder.notify(notifyChar, true);
            } else {
                LOG.debug("TouchGUI notify characteristic {} not present", notifyUuid);
            }
        }

        // Start local handshake: 02 01 Get Device Info (0x27F1, fallback 0x2761).
        // State transitions to INITIALIZED in queuePostBindQueries() after 02 01 / 02 09 / bind finish.
        writeV1(builder, TouchGuiProtocol.getDeviceInfo());
        mainHandler.postDelayed(handshakeTimeoutRunnable, HANDSHAKE_TIMEOUT_MS);
        return builder;
    }

    @Override
    @NonNull
    public TransactionBuilder performInitialized(@NonNull final String taskName) throws IOException {
        if (isConnected() && getDevice().getState() == GBDevice.State.INITIALIZING) {
            // Avoid re-running initializeDevice() and wiping handshake state while 02 01 / 02 09 / bind are in flight.
            return createTransactionBuilder(taskName);
        }
        return super.performInitialized(taskName);
    }

    @Override
    public void onConnectionStateChange(@NonNull final BluetoothGatt gatt,
                                        final int status,
                                        final int newState) {
        super.onConnectionStateChange(gatt, status, newState);
        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            LOG.info("TouchGUI disconnected (status={}); resetting handshake and health sync state", status);
            mainHandler.removeCallbacks(healthTimeoutRunnable);
            mainHandler.removeCallbacks(handshakeTimeoutRunnable);
            handshakeComplete = false;
            synchronized (healthLock) {
                healthSyncActive = false;
                pendingHealthCommands.clear();
                resetActiveHealthBuffersLocked();
            }
            clearBusyState();
        }
    }

    @Override
    public void dispose() {
        mainHandler.removeCallbacks(healthTimeoutRunnable);
        mainHandler.removeCallbacks(handshakeTimeoutRunnable);
        dbExecutor.shutdownNow();
        super.dispose();
    }

    @Override
    public boolean onCharacteristicChanged(@NonNull final BluetoothGatt gatt,
                                           @NonNull final BluetoothGattCharacteristic characteristic,
                                           @NonNull final byte[] value) {
        if (super.onCharacteristicChanged(gatt, characteristic, value)) {
            return true;
        }
        final UUID uuid = characteristic.getUuid();
        if (!isTouchGuiNotifyUuid(uuid)) {
            return false;
        }

        LOG.info("TouchGUI RX [{}]: {}", uuid, TouchGuiProtocol.toHex(value));

        if (value.length < 2) {
            return true;
        }
        if (value[0] == TouchGuiProtocol.V2_FRAME_PREFIX) {
            LOG.debug("TouchGUI V2 RX packet ({} bytes) on {}", value.length, uuid);
            return true;
        }

        handleV1Packet(value);
        return true;
    }

    private void handleV1Packet(@NonNull final byte[] data) {
        final byte group = data[0];
        final byte cmd = data[1];

        if (group == TouchGuiProtocol.GROUP_INFO) {
            handleInfoResponse(cmd, data);
        } else if (group == TouchGuiProtocol.GROUP_BIND || group == TouchGuiProtocol.GROUP_BIND_ALT) {
            if (cmd == TouchGuiProtocol.CMD_BIND_INIT) {
                handleBindInitResponse(data);
            } else if (cmd == TouchGuiProtocol.CMD_BIND_AUTH) {
                LOG.info("TouchGUI bind challenge response ack: {}", TouchGuiProtocol.toHex(data));
                queuePostBindQueries();
            }
        } else if (group == TouchGuiProtocol.GROUP_HEALTH) {
            handleHealthResponse(cmd, data);
        } else if (group == TouchGuiProtocol.GROUP_SETTINGS && cmd == TouchGuiProtocol.CMD_SET_TIME) {
            LOG.info("TouchGUI set-time ack: {}", TouchGuiProtocol.toHex(data));
        } else if (group == TouchGuiProtocol.GROUP_SETTINGS && cmd == TouchGuiProtocol.CMD_USER_PROFILE_WRITE) {
            LOG.info("TouchGUI set-user-profile ack: {}", TouchGuiProtocol.toHex(data));
        } else if (group == TouchGuiProtocol.GROUP_SETTINGS && cmd == TouchGuiProtocol.CMD_AUTO_HR_WRITE) {
            LOG.info("TouchGUI set-auto-HR ack: {}", TouchGuiProtocol.toHex(data));
        } else if (group == TouchGuiProtocol.GROUP_NOTIFY && cmd == TouchGuiProtocol.CMD_CALL_NOTIFY) {
            LOG.info("TouchGUI call-notify ack: {}", TouchGuiProtocol.toHex(data));
        }
    }

    private void handleInfoResponse(final byte cmd, @NonNull final byte[] data) {
        switch (cmd) {
            case TouchGuiProtocol.CMD_DEVICE_INFO: {
                final TouchGuiProtocol.DeviceInfo info = TouchGuiProtocol.parseDeviceInfo(data);
                if (info == null) {
                    LOG.warn("TouchGUI failed to parse 02 01 device info: {}", TouchGuiProtocol.toHex(data));
                    return;
                }
                deviceInfo = info;
                LOG.info("TouchGUI deviceInfo: productId={}, versionCode={}, runMode={}, batteryStatus={}, batteryEnergy={}, paired={}, platform={}, protocolVersion={}",
                        info.productId, info.versionCode, info.runMode, info.batteryStatus,
                        info.batteryEnergy, info.paired, info.platform, info.protocolVersion);

                final GBDeviceEventVersionInfo versionEvent = new GBDeviceEventVersionInfo();
                versionEvent.hwVersion = "ID " + info.productId + " (plat " + info.platform + ")";
                versionEvent.fwVersion = "v" + info.versionCode + " (proto " + info.protocolVersion + ")";
                evaluateGBDeviceEvent(versionEvent);

                final TransactionBuilder builder = createTransactionBuilder("TouchGUI query capabilities");
                writeV1(builder, TouchGuiProtocol.getCapabilities(info.protocolVersion));
                builder.queue();
                break;
            }
            case TouchGuiProtocol.CMD_CAPS_LEGACY: {
                LOG.info("TouchGUI legacy capabilities (02 02): {}", TouchGuiProtocol.toHex(data));
                proceedAfterCapabilities();
                break;
            }
            case TouchGuiProtocol.CMD_CAPS_EXTENDED: {
                caps09 = Arrays.copyOf(data, data.length);
                invertNotificationText = hasCapFlag(caps09,
                        TouchGuiProtocol.CAP_09_INVERT_TEXT_OFFSET,
                        TouchGuiProtocol.CAP_09_INVERT_TEXT_MASK);
                singlePacketCall = hasCapFlag(caps09,
                        TouchGuiProtocol.CAP_09_SINGLE_CALL_OFFSET,
                        TouchGuiProtocol.CAP_09_SINGLE_CALL_MASK);
                LOG.info("TouchGUI extended capabilities (02 09): invertText={}, singlePacketCall={}, raw={}",
                        invertNotificationText, singlePacketCall, TouchGuiProtocol.toHex(data));
                proceedAfterCapabilities();
                break;
            }
            case TouchGuiProtocol.CMD_BT_MAC: {
                LOG.info("TouchGUI BT MAC response (02 04): {}", TouchGuiProtocol.toHex(data));
                break;
            }
            case TouchGuiProtocol.CMD_BATTERY: {
                handleBatteryResponse(data);
                break;
            }
            case TouchGuiProtocol.CMD_AUTO_SPO2_READ: {
                LOG.info("TouchGUI auto-SpO2 config (02 12): {}", TouchGuiProtocol.toHex(data));
                break;
            }
            case TouchGuiProtocol.CMD_USER_PROFILE_READ: {
                handleUserProfileResponse(data);
                break;
            }
            case TouchGuiProtocol.CMD_AUTO_HR_READ: {
                handleAutoHrConfigResponse(data);
                break;
            }
            case TouchGuiProtocol.CMD_V2_HEALTH_COUNTS: {
                LOG.info("TouchGUI V2 health counts (02 F3): {}", TouchGuiProtocol.toHex(data));
                boolean advanceAfterV2Counts = false;
                synchronized (healthLock) {
                    if (healthSyncActive
                            && currentHealthCommand != null
                            && currentHealthCommand.length >= 2
                            && currentHealthCommand[0] == TouchGuiProtocol.GROUP_INFO
                            && currentHealthCommand[1] == TouchGuiProtocol.CMD_V2_HEALTH_COUNTS) {
                        advanceAfterV2Counts = true;
                    }
                }
                if (advanceAfterV2Counts) {
                    sendNextHealthCommandOrFinish();
                }
                break;
            }
            default:
                break;
        }
    }

    private void proceedAfterCapabilities() {
        final TouchGuiProtocol.DeviceInfo info = deviceInfo;
        if (info != null && !info.paired) {
            LOG.info("TouchGUI watch reports unpaired; starting local bind for productId={}", info.productId);
            final TransactionBuilder builder = createTransactionBuilder("TouchGUI bind init");
            writeV1(builder, TouchGuiProtocol.bindRequest(info.productId));
            builder.queue();
        } else {
            queuePostBindQueries();
        }
    }

    private void handleBindInitResponse(@NonNull final byte[] data) {
        final TouchGuiProtocol.BindResult result = TouchGuiProtocol.parseBindResult(data);
        if (result == null) {
            LOG.warn("TouchGUI failed to parse bind response: {}", TouchGuiProtocol.toHex(data));
            return;
        }
        final int productId = deviceInfo != null ? deviceInfo.productId : 0;
        LOG.info("TouchGUI bind init result={}, challengeLen={}",
                result.resultCode, result.challenge != null ? result.challenge.length : 0);
        if (result.resultCode != 0) {
            LOG.warn("TouchGUI bind init returned non-zero resultCode={}", result.resultCode);
            return;
        }
        if (result.challenge != null && result.challenge.length >= 12) {
            final TransactionBuilder builder = createTransactionBuilder("TouchGUI bind challenge response");
            writeV1(builder, TouchGuiProtocol.bindChallengeResponse(productId, result.challenge));
            builder.queue();
        } else {
            queuePostBindQueries();
        }
    }

    private void queuePostBindQueries() {
        mainHandler.removeCallbacks(handshakeTimeoutRunnable);
        handshakeComplete = true;
        final TouchGuiProtocol.DeviceInfo info = deviceInfo;
        final int protocolVersion = info != null ? info.protocolVersion : 0;
        final int productId = info != null ? info.productId : 0;
        final byte[] timePkt = TouchGuiProtocol.setTime(Calendar.getInstance(), protocolVersion, productId);
        LOG.info("TouchGUI TX post-bind setTime (proto={}, prod={}): {}",
                protocolVersion, productId, TouchGuiProtocol.toHex(timePkt));
        final TransactionBuilder builder = createTransactionBuilder("TouchGUI post-bind init");
        writeV1(builder, TouchGuiProtocol.getBtMac());
        writeV1(builder, timePkt);
        writeV1(builder, TouchGuiProtocol.getBattery());
        writeV1(builder, TouchGuiProtocol.getUserProfile());
        writeV1(builder, TouchGuiProtocol.getAutoHrConfig());
        builder.setDeviceState(GBDevice.State.INITIALIZED);
        builder.queue();
    }

    private void handleUserProfileResponse(@NonNull final byte[] data) {
        final TouchGuiProtocol.UserProfile profile = TouchGuiProtocol.parseUserProfile(data);
        if (profile == null) {
            LOG.warn("TouchGUI failed to parse 02 B1 user profile: {}", TouchGuiProtocol.toHex(data));
            return;
        }
        LOG.info("TouchGUI user profile (02 B1): height={}cm, weight={}kg, gender={}, dob={}-{}-{}",
                profile.heightCm, profile.weightKg, profile.gender,
                profile.birthYear, profile.birthMonth, profile.birthDay);
        if (profile.heightCm == 0 || profile.weightKg == 0 || profile.birthYear == 0) {
            final ActivityUser user = new ActivityUser();
            final LocalDate dob = user.getDateOfBirth();
            final int heightCm = user.getHeightCm();
            final int weightKg = user.getWeightKg();
            if (heightCm > 0 && weightKg > 0 && dob != null && dob.getYear() > 0) {
                final byte[] profilePkt = TouchGuiProtocol.setUserProfile(
                        heightCm, weightKg, user.getGender() == ActivityUser.GENDER_MALE,
                        dob.getYear(), dob.getMonthValue(), dob.getDayOfMonth());
                LOG.info("TouchGUI TX initialize unset user profile (03 10): {}",
                        TouchGuiProtocol.toHex(profilePkt));
                final TransactionBuilder builder = createTransactionBuilder("TouchGUI set user profile");
                writeV1(builder, profilePkt);
                builder.queue();
            }
        }
    }

    private void handleAutoHrConfigResponse(@NonNull final byte[] data) {
        final TouchGuiProtocol.AutoHrConfig cfg = TouchGuiProtocol.parseAutoHrConfig(data);
        if (cfg == null) {
            LOG.warn("TouchGUI failed to parse 02 B5 auto-HR config: {}", TouchGuiProtocol.toHex(data));
            return;
        }
        LOG.info("TouchGUI auto-HR config (02 B5): mode=0x{}, hasRange={}, window={}:{}–{}:{}, intervalMin={}",
                String.format("%02X", cfg.mode), cfg.hasRange,
                cfg.startHour, cfg.startMinute, cfg.stopHour, cfg.stopMinute, cfg.intervalMinutes);
        // Enable 24h periodic HR when disabled/unset or limited to a narrower window
        // (dv3.java:135 in the official app defaults stopHour=11, stopMinute=59).
        final boolean fullDay = cfg.hasRange
                && cfg.startHour == 0 && cfg.startMinute == 0
                && cfg.stopHour == 23 && cfg.stopMinute == 59;
        if (!autoHrDisabledExplicitly
                && (cfg.mode != TouchGuiProtocol.AUTO_HR_MODE_ENABLED || cfg.intervalMinutes <= 0 || !fullDay)) {
            final int intervalMin = cfg.intervalMinutes > 0 ? cfg.intervalMinutes : DEFAULT_AUTO_HR_INTERVAL_MIN;
            final byte[] enablePkt = TouchGuiProtocol.setAutoHrConfig(
                    true, 0, 0, 23, 59, intervalMin);
            LOG.info("TouchGUI TX enable 24h auto-HR: {}", TouchGuiProtocol.toHex(enablePkt));
            final TransactionBuilder builder = createTransactionBuilder("TouchGUI enable auto-HR");
            writeV1(builder, enablePkt);
            builder.queue();
        }
    }

    private void handleBatteryResponse(@NonNull final byte[] data) {
        final TouchGuiProtocol.BatteryInfo battery = TouchGuiProtocol.parseBatteryInfo(data);
        if (battery == null) {
            LOG.warn("TouchGUI failed to parse 02 05 battery info: {}", TouchGuiProtocol.toHex(data));
            return;
        }
        // Live capture on FT_A9505_F5F1 confirmed voltageRaw is in mV (4100 -> 4.10 V) and status=0 when discharging.
        LOG.info("TouchGUI battery: level={}%, status={}, voltageRaw={}, type={}, lastCharging={}",
                battery.level, battery.status, battery.voltageRaw, battery.type,
                battery.lastCharging != null ? battery.lastCharging.getTime() : null);

        final GBDeviceEventBatteryInfo batteryEvent = new GBDeviceEventBatteryInfo();
        batteryEvent.level = Math.max(0, Math.min(100, battery.level));
        batteryEvent.state = battery.status == 0 ? BatteryState.BATTERY_NORMAL : BatteryState.UNKNOWN;
        if (battery.voltageRaw > 0) {
            batteryEvent.voltage = battery.voltageRaw / 1000.0f;
        }
        batteryEvent.lastChargeTime = battery.lastCharging;
        evaluateGBDeviceEvent(batteryEvent);
    }

    private void handleHealthResponse(final byte cmd, @NonNull final byte[] data) {
        if (healthSyncActive) {
            scheduleHealthTimeout();
        }
        if (cmd == TouchGuiProtocol.CMD_HEALTH_START) {
            final TouchGuiProtocol.HealthCounts counts = TouchGuiProtocol.parseHealthCounts(data);
            if (counts != null) {
                LOG.info("TouchGUI health counts: stepDays={}, sleepDays={}, hrDays={}, bpDays={}",
                        counts.stepDays, counts.sleepDays, counts.heartRateDays, counts.bpDays);
            } else {
                LOG.warn("TouchGUI failed to parse 08 01 health counts: {}", TouchGuiProtocol.toHex(data));
            }
            // Match official Fastrack sync order captured in btsnoop_hci.log:
            // 08 01 -> 02 F3 (on 0x27F6) -> 08 07 01 (HR) -> 08 03 01 (steps) -> 08 04 01 (sleep),
            // then probe alternate channels (08 05 / 08 06 / 08 08) afterwards so empty alternates
            // never run ahead of primary HR/steps/sleep.
            synchronized (healthLock) {
                resetActiveHealthBuffersLocked();
                pendingHealthCommands.clear();
                pendingArchivedStepDays = counts != null ? counts.stepDays : 0;
                pendingArchivedSleepDays = counts != null ? counts.sleepDays : 0;
                pendingArchivedHrDays = counts != null ? counts.heartRateDays : 0;
                pendingHealthCommands.add(TouchGuiProtocol.getV2HealthCounts());
                pendingHealthCommands.add(TouchGuiProtocol.readHeartRate(false));
                pendingHealthCommands.add(TouchGuiProtocol.readSteps(false));
                pendingHealthCommands.add(TouchGuiProtocol.readSleep(false));
                pendingHealthCommands.add(TouchGuiProtocol.readSteps(true));
                pendingHealthCommands.add(TouchGuiProtocol.readSleep(true));
                pendingHealthCommands.add(TouchGuiProtocol.readHeartRate(true));
            }
            sendNextHealthCommandOrFinish();
            return;
        }

        if (cmd == TouchGuiProtocol.CMD_HEALTH_STEPS || cmd == TouchGuiProtocol.CMD_HEALTH_STEPS_ALT) {
            final int seq = data.length >= 3 ? (data[2] & 0xFF) : 0;
            if (seq == 1) {
                final TouchGuiProtocol.StepHeader header = TouchGuiProtocol.parseStepHeaderPacket(data);
                synchronized (healthLock) {
                    activeStepHeader = header;
                    activeStepSlots.clear();
                }
                if (header != null) {
                    LOG.info("TouchGUI step header: {}-{}-{}, offsetMin={}, intervalMin={}, items={}, pkts={}",
                            header.year, header.month, header.day,
                            header.minuteOffset, header.perMinute,
                            header.itemCount, header.packetCount);
                }
            } else if (seq == 2) {
                final TouchGuiProtocol.StepTotals totals = TouchGuiProtocol.parseStepTotalsPacket(data);
                if (totals != null) {
                    LOG.info("TouchGUI step totals: steps={}, calories={}, distance={}, activeTime={}",
                            totals.totalSteps, totals.totalCalories, totals.totalDistance, totals.totalActiveTime);
                }
            } else if (seq >= 3) {
                final List<TouchGuiProtocol.StepSlot> slots = TouchGuiProtocol.parseStepDataPacket(data);
                synchronized (healthLock) {
                    activeStepSlots.addAll(slots);
                }
            }
            return;
        }

        if (cmd == TouchGuiProtocol.CMD_HEALTH_SLEEP || cmd == TouchGuiProtocol.CMD_HEALTH_SLEEP_ALT) {
            final int seq = data.length >= 3 ? (data[2] & 0xFF) : 0;
            if (seq == 1) {
                final TouchGuiProtocol.SleepHeader header = TouchGuiProtocol.parseSleepHeaderPacket(data);
                synchronized (healthLock) {
                    activeSleepHeader = header;
                    activeSleepStages.clear();
                }
                if (header != null) {
                    LOG.info("TouchGUI sleep header (cmd=0x{}): {}-{}-{} end={}:{}, totalMin={}, items={}",
                            String.format("%02X", cmd & 0xFF),
                            header.year, header.month, header.day,
                            header.endHour, header.endMinute,
                            header.totalMinutes, header.itemCount);
                }
            } else if (seq == 2) {
                final TouchGuiProtocol.SleepTotals totals = TouchGuiProtocol.parseSleepTotalsPacket(data);
                if (totals != null) {
                    LOG.info("TouchGUI sleep totals (cmd=0x{}): light={}({}m), deep={}({}m), rem={}({}m), awake={}, score={}",
                            String.format("%02X", cmd & 0xFF),
                            totals.lightCount, totals.lightMinutes,
                            totals.deepCount, totals.deepMinutes,
                            totals.remCount, totals.remMinutes,
                            totals.awakeCount, totals.sleepScore);
                } else {
                    LOG.info("TouchGUI sleep totals (cmd=0x{}): {}",
                            String.format("%02X", cmd & 0xFF), TouchGuiProtocol.toHex(data));
                }
            } else if (seq >= 3) {
                final List<TouchGuiProtocol.SleepStage> stages = TouchGuiProtocol.parseSleepDataPacket(data);
                synchronized (healthLock) {
                    activeSleepStages.addAll(stages);
                }
            }
            return;
        }

        if (cmd == TouchGuiProtocol.CMD_HEALTH_HR || cmd == TouchGuiProtocol.CMD_HEALTH_HR_ALT) {
            final int seq = data.length >= 3 ? (data[2] & 0xFF) : 0;
            if (seq == 1) {
                final TouchGuiProtocol.HrHeader header = TouchGuiProtocol.parseHrHeaderPacket(data);
                synchronized (healthLock) {
                    activeHrHeader = header;
                    activeHrEntries.clear();
                }
                if (header != null) {
                    LOG.info("TouchGUI HR header: {}-{}-{}, offsetMin={}, silentHr={}, items={}",
                            header.year, header.month, header.day,
                            header.minuteOffset, header.silentHr,
                            header.itemCount);
                }
            } else if (seq >= 3) {
                final List<TouchGuiProtocol.HrEntry> entries = TouchGuiProtocol.parseHrDataPacket(data);
                synchronized (healthLock) {
                    activeHrEntries.addAll(entries);
                }
            }
            return;
        }

        if (cmd == TouchGuiProtocol.CMD_HEALTH_END_STREAM) {
            LOG.debug("TouchGUI health stream end (08 EE)");
            final boolean continueSync = healthSyncActive;
            flushActiveHealthBuffers(continueSync);
            return;
        }
    }

    private void resetActiveHealthBuffersLocked() {
        activeStepHeader = null;
        activeStepSlots.clear();
        activeSleepHeader = null;
        activeSleepStages.clear();
        activeHrHeader = null;
        activeHrEntries.clear();
    }

    private void flushActiveHealthBuffers(final boolean advanceSync) {
        final TouchGuiProtocol.StepHeader stepHeader;
        final List<TouchGuiProtocol.StepSlot> stepSlots;
        final TouchGuiProtocol.SleepHeader sleepHeader;
        final List<TouchGuiProtocol.SleepStage> sleepStages;
        final TouchGuiProtocol.HrHeader hrHeader;
        final List<TouchGuiProtocol.HrEntry> hrEntries;
        final byte[] completedCmd;

        synchronized (healthLock) {
            completedCmd = currentHealthCommand;
            stepHeader = activeStepHeader;
            stepSlots = (stepHeader != null && !activeStepSlots.isEmpty())
                    ? new ArrayList<>(activeStepSlots) : null;
            sleepHeader = activeSleepHeader;
            sleepStages = (sleepHeader != null && !activeSleepStages.isEmpty())
                    ? new ArrayList<>(activeSleepStages) : null;
            hrHeader = activeHrHeader;
            hrEntries = (hrHeader != null && !activeHrEntries.isEmpty())
                    ? new ArrayList<>(activeHrEntries) : null;
            resetActiveHealthBuffersLocked();
        }

        if (stepSlots == null && sleepStages == null && hrEntries == null) {
            if (advanceSync) {
                sendNextHealthCommandOrFinish();
            }
            return;
        }

        // Persist first on the DB executor, then queue 08 xx 02 ack only when archived days remain
        // and the write succeeded (matches ycc.java / k2a.java / nc.java:384 without clearing empty buffers).
        runOnDbExecutor(() -> {
            boolean persisted = false;
            if (stepSlots != null) {
                persisted |= persistStepSamples(stepHeader, stepSlots);
            }
            if (sleepStages != null) {
                persisted |= persistSleepSamples(sleepHeader, sleepStages);
            }
            if (hrEntries != null) {
                persisted |= persistHrSamples(hrHeader, hrEntries);
            }
            if (advanceSync && healthSyncActive) {
                if (persisted && completedCmd != null && completedCmd.length >= 2) {
                    queueArchivedDayAckIfNeeded(completedCmd[1]);
                }
                sendNextHealthCommandOrFinish();
            }
        });
    }

    private void queueArchivedDayAckIfNeeded(final byte cmdId) {
        final byte[] ack;
        final byte[] nextRead;
        synchronized (healthLock) {
            if ((cmdId == TouchGuiProtocol.CMD_HEALTH_STEPS || cmdId == TouchGuiProtocol.CMD_HEALTH_STEPS_ALT)
                    && pendingArchivedStepDays > 0) {
                pendingArchivedStepDays--;
                final boolean alt = cmdId == TouchGuiProtocol.CMD_HEALTH_STEPS_ALT;
                ack = TouchGuiProtocol.ackSteps(alt);
                nextRead = pendingArchivedStepDays > 0 ? TouchGuiProtocol.readSteps(alt) : null;
            } else if ((cmdId == TouchGuiProtocol.CMD_HEALTH_SLEEP || cmdId == TouchGuiProtocol.CMD_HEALTH_SLEEP_ALT)
                    && pendingArchivedSleepDays > 0) {
                pendingArchivedSleepDays--;
                final boolean alt = cmdId == TouchGuiProtocol.CMD_HEALTH_SLEEP_ALT;
                ack = TouchGuiProtocol.ackSleep(alt);
                nextRead = pendingArchivedSleepDays > 0 ? TouchGuiProtocol.readSleep(alt) : null;
            } else if ((cmdId == TouchGuiProtocol.CMD_HEALTH_HR || cmdId == TouchGuiProtocol.CMD_HEALTH_HR_ALT)
                    && pendingArchivedHrDays > 0) {
                pendingArchivedHrDays--;
                final boolean alt = cmdId == TouchGuiProtocol.CMD_HEALTH_HR_ALT;
                ack = TouchGuiProtocol.ackHeartRate(alt);
                nextRead = pendingArchivedHrDays > 0 ? TouchGuiProtocol.readHeartRate(alt) : null;
            } else {
                return;
            }
            if (nextRead != null) {
                pendingHealthCommands.addFirst(nextRead);
            }
        }
        LOG.info("TouchGUI TX health day ack: {}", TouchGuiProtocol.toHex(ack));
        final TransactionBuilder builder = createTransactionBuilder("TouchGUI health day ack");
        writeV2OrHealth(builder, ack);
        builder.queue();
    }

    private void runOnDbExecutor(@NonNull final Runnable task) {
        if (!dbExecutor.isShutdown()) {
            dbExecutor.execute(task);
        }
    }

    private void scheduleHealthTimeout() {
        mainHandler.removeCallbacks(healthTimeoutRunnable);
        mainHandler.postDelayed(healthTimeoutRunnable, HEALTH_SYNC_TIMEOUT_MS);
    }

    private void clearBusyState() {
        GB.updateTransferNotification(null, "", false, 100, getContext());
        if (getDevice().isBusy()) {
            getDevice().unsetBusyTask();
            getDevice().sendDeviceUpdateIntent(getContext());
        }
    }

    private boolean persistStepSamples(@NonNull final TouchGuiProtocol.StepHeader header,
                                       @NonNull final List<TouchGuiProtocol.StepSlot> slots) {
        if (header.perMinute <= 0) {
            return false;
        }
        final Calendar cal = Calendar.getInstance();
        cal.set(header.year, Math.max(0, header.month - 1), header.day, 0, 0, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.MINUTE, header.minuteOffset);
        final long startMs = cal.getTimeInMillis();

        final int count = header.itemCount > 0 ? Math.min(header.itemCount, slots.size()) : slots.size();
        final List<VeryFitStepsSample> samples = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final TouchGuiProtocol.StepSlot slot = slots.get(i);
            if (slot.steps == 0 && slot.calories == 0 && slot.distanceMeters == 0) {
                continue;
            }
            final VeryFitStepsSample sample = new VeryFitStepsSample();
            sample.setTimestamp(startMs + (long) i * header.perMinute * 60_000L);
            sample.setSteps(slot.steps);
            sample.setActiveMinutes(slot.activeMinutes);
            sample.setCalories(slot.calories);
            sample.setDistance(slot.distanceMeters);
            samples.add(sample);
        }
        if (samples.isEmpty()) {
            return false;
        }
        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            for (final VeryFitStepsSample sample : samples) {
                sample.setDevice(device);
                sample.setUser(user);
            }
            new VeryFitStepsSampleProvider(getDevice(), session).addSamples(samples);
            LOG.info("TouchGUI persisted {} step samples", samples.size());
            return true;
        } catch (final Exception ex) {
            LOG.error("TouchGUI failed to persist step samples", ex);
            return false;
        }
    }

    private boolean persistSleepSamples(@NonNull final TouchGuiProtocol.SleepHeader header,
                                        @NonNull final List<TouchGuiProtocol.SleepStage> stages) {
        long tsMs = TouchGuiProtocol.computeSleepStartMillis(header, TimeZone.getDefault());

        final int count = header.itemCount > 0 ? Math.min(header.itemCount, stages.size()) : stages.size();
        final List<GenericSleepStageSample> samples = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final TouchGuiProtocol.SleepStage stage = stages.get(i);
            final GenericSleepStageSample sample = new GenericSleepStageSample();
            sample.setTimestamp(tsMs);
            sample.setDuration(stage.durationMinutes);
            sample.setStage(stage.stage);
            samples.add(sample);
            tsMs += stage.durationMinutes * 60_000L;
        }
        if (samples.isEmpty()) {
            return false;
        }
        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            for (final GenericSleepStageSample sample : samples) {
                sample.setDevice(device);
                sample.setUser(user);
            }
            new GenericSleepStageSampleProvider(getDevice(), session).addSamples(samples);
            LOG.info("TouchGUI persisted {} sleep stage samples", samples.size());
            return true;
        } catch (final Exception ex) {
            LOG.error("TouchGUI failed to persist sleep stage samples", ex);
            return false;
        }
    }

    private boolean persistHrSamples(@NonNull final TouchGuiProtocol.HrHeader header,
                                     @NonNull final List<TouchGuiProtocol.HrEntry> entries) {
        final Calendar cal = Calendar.getInstance();
        cal.set(header.year, Math.max(0, header.month - 1), header.day, 0, 0, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.MINUTE, header.minuteOffset);

        final int limit = header.itemCount > 0 ? header.itemCount : Integer.MAX_VALUE;
        int parsedCount = 0;
        final List<GenericHeartRateSample> samples = new ArrayList<>();
        for (final TouchGuiProtocol.HrEntry entry : entries) {
            if (parsedCount >= limit) {
                break;
            }
            parsedCount++;
            cal.add(Calendar.MINUTE, entry.deltaMinutes);
            if (entry.bpm <= 0) {
                continue;
            }
            final GenericHeartRateSample sample = new GenericHeartRateSample();
            sample.setTimestamp(cal.getTimeInMillis());
            sample.setHeartRate(entry.bpm);
            samples.add(sample);
        }
        if (samples.isEmpty()) {
            return false;
        }
        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();
            final Device device = DBHelper.getDevice(getDevice(), session);
            final User user = DBHelper.getUser(session);
            for (final GenericHeartRateSample sample : samples) {
                sample.setDevice(device);
                sample.setUser(user);
            }
            new GenericHeartRateSampleProvider(getDevice(), session).addSamples(samples);
            LOG.info("TouchGUI persisted {} heart rate samples", samples.size());
            return true;
        } catch (final Exception ex) {
            LOG.error("TouchGUI failed to persist heart rate samples", ex);
            return false;
        }
    }

    private void sendNextHealthCommandOrFinish() {
        final byte[] next;
        synchronized (healthLock) {
            next = pendingHealthCommands.pollFirst();
            currentHealthCommand = next;
        }
        if (next != null) {
            scheduleHealthTimeout();
            LOG.info("TouchGUI TX health stream: {}", TouchGuiProtocol.toHex(next));
            final TransactionBuilder builder = createTransactionBuilder("TouchGUI health sync next");
            writeV2OrHealth(builder, next);
            builder.queue();
        } else {
            finishHealthSync();
        }
    }

    private void finishHealthSync() {
        mainHandler.removeCallbacks(healthTimeoutRunnable);
        flushActiveHealthBuffers(false);
        synchronized (healthLock) {
            healthSyncActive = false;
            pendingHealthCommands.clear();
            currentHealthCommand = null;
            pendingArchivedStepDays = 0;
            pendingArchivedSleepDays = 0;
            pendingArchivedHrDays = 0;
        }
        final TransactionBuilder builder = createTransactionBuilder("TouchGUI health sync finish");
        writeV2OrHealth(builder, TouchGuiProtocol.finishHealthSync());
        builder.queue();

        GB.signalActivityDataFinish(getDevice());
        clearBusyState();
    }

    @Override
    public void onSetTime() {
        final int protocolVersion = deviceInfo != null ? deviceInfo.protocolVersion : 0;
        final int productId = deviceInfo != null ? deviceInfo.productId : 0;
        final byte[] pkt = TouchGuiProtocol.setTime(Calendar.getInstance(), protocolVersion, productId);
        LOG.info("TouchGUI TX setTime: {}", TouchGuiProtocol.toHex(pkt));
        try {
            final TransactionBuilder builder = performInitialized("TouchGUI set time");
            writeV1(builder, pkt);
            builder.queue();
        } catch (final IOException ex) {
            LOG.error("TouchGUI failed to set time", ex);
        }
    }

    @Override
    public void onNotification(@NonNull final NotificationSpec notificationSpec) {
        final String appName = notificationSpec.getSourceName();
        final String title = notificationSpec.getTitle() != null
                ? notificationSpec.getTitle() : notificationSpec.getSender();
        final String body = notificationSpec.getBody();
        final int protocolVersion = deviceInfo != null ? deviceInfo.protocolVersion : 0;
        final int maxWriteLen = AbstractBTLEDeviceSupport.calcMaxWriteChunk(getMTU());
        final int seqId = nextV2SeqId();

        final List<byte[]> chunks = TouchGuiProtocol.buildAppNotification(
                appName, title, body, DEFAULT_APP_NOTIFICATION_ICON,
                protocolVersion, invertNotificationText, seqId, maxWriteLen);
        LOG.info("TouchGUI TX notification: app={}, titleLen={}, bodyLen={}, chunks={}",
                appName, title != null ? title.length() : 0, body != null ? body.length() : 0, chunks.size());
        try {
            final TransactionBuilder builder = performInitialized("TouchGUI app notification");
            for (final byte[] chunk : chunks) {
                writeV2OrHealth(builder, chunk);
            }
            builder.queue();
        } catch (final IOException ex) {
            LOG.error("TouchGUI failed to send notification", ex);
        }
    }

    @Override
    public void onSetCallState(@NonNull final CallSpec callSpec) {
        if (callSpec.getCommand() != CallSpec.CALL_INCOMING) {
            return;
        }
        final int maxWriteLen = AbstractBTLEDeviceSupport.calcMaxWriteChunk(getMTU());
        final List<byte[]> packets = TouchGuiProtocol.buildCallNotification(
                callSpec.getNumber(), callSpec.getName(),
                invertNotificationText, singlePacketCall, maxWriteLen);
        LOG.info("TouchGUI TX incoming call: numberPresent={}, namePresent={}, packets={}",
                callSpec.getNumber() != null, callSpec.getName() != null, packets.size());
        try {
            final TransactionBuilder builder = performInitialized("TouchGUI incoming call");
            for (final byte[] pkt : packets) {
                writeV1(builder, pkt);
            }
            builder.queue();
        } catch (final IOException ex) {
            LOG.error("TouchGUI failed to send call notification", ex);
        }
    }

    @Override
    public void onSetMusicInfo(@NonNull final MusicSpec musicSpec) {
        if (musicSpec.getTrack() != null && !musicSpec.getTrack().isEmpty()) {
            lastMusicTitle = musicSpec.getTrack();
        } else if (musicSpec.getArtist() != null && !musicSpec.getArtist().isEmpty()) {
            lastMusicTitle = musicSpec.getArtist();
        }
        sendMusicSync();
    }

    @Override
    public void onSetMusicState(@NonNull final MusicStateSpec stateSpec) {
        lastMusicPlaying = stateSpec.getState() == MusicStateSpec.STATE_PLAYING;
        sendMusicSync();
    }

    private void sendMusicSync() {
        final int maxWriteLen = AbstractBTLEDeviceSupport.calcMaxWriteChunk(getMTU());
        final int seqId = nextV2SeqId();
        final List<byte[]> chunks = TouchGuiProtocol.buildMusicSync(
                lastMusicPlaying, lastMusicTitle, 0, 0, seqId, maxWriteLen);
        LOG.info("TouchGUI TX music: playing={}, titleLen={}, chunks={}",
                lastMusicPlaying, lastMusicTitle != null ? lastMusicTitle.length() : 0, chunks.size());
        try {
            final TransactionBuilder builder = performInitialized("TouchGUI music sync");
            for (final byte[] chunk : chunks) {
                writeV2OrHealth(builder, chunk);
            }
            builder.queue();
        } catch (final IOException ex) {
            LOG.error("TouchGUI failed to send music sync", ex);
        }
    }

    @Override
    public void onFetchRecordedData(final int dataTypes) {
        synchronized (healthLock) {
            if (healthSyncActive) {
                LOG.debug("TouchGUI health sync already in progress");
                return;
            }
            healthSyncActive = true;
            pendingHealthCommands.clear();
        }
        scheduleHealthTimeout();
        GB.updateTransferNotification(getContext().getString(R.string.busy_task_fetch_activity_data),
                "", true, 0, getContext());
        getDevice().setBusyTask(R.string.busy_task_fetch_activity_data, getContext());
        getDevice().sendDeviceUpdateIntent(getContext());

        try {
            final TransactionBuilder builder = performInitialized("TouchGUI health sync start");
            writeV2OrHealth(builder, TouchGuiProtocol.startHealthSync());
            builder.queue();
        } catch (final IOException ex) {
            mainHandler.removeCallbacks(healthTimeoutRunnable);
            synchronized (healthLock) {
                healthSyncActive = false;
                pendingHealthCommands.clear();
            }
            clearBusyState();
            LOG.error("TouchGUI failed to start health sync", ex);
        }
    }

    @Override
    public void onSetHeartRateMeasurementInterval(final int seconds) {
        final boolean enabled = seconds > 0;
        autoHrDisabledExplicitly = !enabled;
        final int intervalMin = enabled ? Math.max(1, Math.min(255, seconds / 60)) : 0;
        final byte[] pkt = TouchGuiProtocol.setAutoHrConfig(
                enabled, 0, 0, enabled ? 23 : 0, enabled ? 59 : 0, intervalMin);
        LOG.info("TouchGUI TX auto-HR interval (seconds={}): {}", seconds, TouchGuiProtocol.toHex(pkt));
        try {
            final TransactionBuilder builder = performInitialized("TouchGUI set auto-HR interval");
            writeV1(builder, pkt);
            builder.queue();
        } catch (final IOException ex) {
            LOG.error("TouchGUI failed to set auto-HR interval", ex);
        }
    }

    @Override
    public void onFindDevice(final boolean start) {
        // TODO: No confirmed TouchGUI find-watch opcode was found in fastrack_src/; avoid sending
        // unverified bytes until captured from live traffic against 0x2761 / 0x27F1.
        LOG.info("TouchGUI onFindDevice(start={}) TODO: opcode unconfirmed for 0x2761", start);
    }

    private void writeV1(@NonNull final TransactionBuilder builder, @NonNull final byte[] payload) {
        final BluetoothGattCharacteristic target = getFirstCharacteristic(
                TouchGuiProtocol.UUID_CHAR_AUX_V1_TX,
                TouchGuiProtocol.UUID_CHAR_PRIMARY_TX);
        writePreferringNoResponse(builder, target, payload);
    }

    private void writeV2OrHealth(@NonNull final TransactionBuilder builder, @NonNull final byte[] payload) {
        final BluetoothGattCharacteristic target = getFirstCharacteristic(
                TouchGuiProtocol.UUID_CHAR_AUX_V2_TX,
                TouchGuiProtocol.UUID_CHAR_PRIMARY_TX);
        writePreferringNoResponse(builder, target, payload);
    }

    @Nullable
    private BluetoothGattCharacteristic getFirstCharacteristic(@NonNull final UUID preferred,
                                                               @NonNull final UUID fallback) {
        final BluetoothGattCharacteristic ch = getCharacteristic(preferred);
        return ch != null ? ch : getCharacteristic(fallback);
    }

    private void writePreferringNoResponse(@NonNull final TransactionBuilder builder,
                                           @Nullable final BluetoothGattCharacteristic characteristic,
                                           @NonNull final byte[] payload) {
        if (characteristic == null) {
            LOG.warn("TouchGUI write skipped: characteristic not found for payload {}",
                    TouchGuiProtocol.toHex(payload));
            return;
        }
        final boolean syncWrites = GBApplication.getDevicePrefs(getDevice())
                .getBoolean(DeviceSettingsPreferenceConst.PREFS_DEVICE_GATT_SYNCHRONOUS_WRITES, false);
        if (!syncWrites && (characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        }
        builder.write(characteristic, payload);
    }

    private int nextV2SeqId() {
        return v2SeqId.getAndUpdate(current -> current >= 65534 ? 1 : current + 1);
    }

    private static boolean isTouchGuiNotifyUuid(@NonNull final UUID uuid) {
        for (final UUID candidate : NOTIFY_CHARACTERISTICS) {
            if (candidate.equals(uuid)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCapFlag(@Nullable final byte[] caps, final int offset, final int mask) {
        return caps != null && offset >= 0 && offset < caps.length && (caps[offset] & mask) != 0;
    }
}
