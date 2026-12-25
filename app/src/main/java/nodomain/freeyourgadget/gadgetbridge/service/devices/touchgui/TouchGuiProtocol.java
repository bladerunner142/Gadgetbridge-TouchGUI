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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Clean-room packet encoder, decoder, and CRC helper for the TouchGUI BLE protocol
 * documented in touchgui_protocol.md (Fastrack Smart FT_A9505 series).
 */
public final class TouchGuiProtocol {
    // Primary service (0x2760): extended/sport/secondary channels
    public static final UUID UUID_SERVICE_TOUCHGUI = UUID.fromString("00002760-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_PRIMARY_TX = UUID.fromString("00002761-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_PRIMARY_RX = UUID.fromString("00002762-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_SECONDARY_BIDIR = UUID.fromString("00002763-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_SECONDARY_RX = UUID.fromString("00002764-0000-1000-8000-00805f9b34fb");

    // Auxiliary service (0x27F0): primary TouchGUI V1/V2 command channels
    public static final UUID UUID_SERVICE_AUX = UUID.fromString("000027f0-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_AUX_V1_TX = UUID.fromString("000027f1-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_AUX_V1_RX = UUID.fromString("000027f2-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_AUX_V2_TX = UUID.fromString("000027f6-0000-1000-8000-00805f9b34fb");
    public static final UUID UUID_CHAR_AUX_V2_RX = UUID.fromString("000027f7-0000-1000-8000-00805f9b34fb");

    public static final int TARGET_MTU = 247;

    // V2 framing constants (0x33 prefix + DA AD DA AD magic + version 0x01 + CRC-16/CCITT-FALSE)
    public static final byte V2_FRAME_PREFIX = 0x33;
    public static final byte[] V2_MAGIC = new byte[]{(byte) 0xDA, (byte) 0xAD, (byte) 0xDA, (byte) 0xAD};
    public static final byte V2_VERSION = 0x01;
    public static final short V2_CMD_MUSIC_SYNC = 0x000A;
    public static final short V2_CMD_APP_NOTIFICATION = 0x000B;

    // V1 command groups and IDs
    public static final byte GROUP_INFO = 0x02;
    public static final byte CMD_DEVICE_INFO = 0x01;
    public static final byte CMD_CAPS_LEGACY = 0x02;
    public static final byte CMD_BT_MAC = 0x04;
    public static final byte CMD_BATTERY = 0x05;
    public static final byte CMD_SERIAL_NUMBER = 0x06;
    public static final byte CMD_CAPS_EXTENDED = 0x09;
    public static final byte CMD_AUTO_SPO2_READ = 0x12;     // qai in y8i.java:215 / k.java:76-84
    public static final byte CMD_USER_PROFILE_READ = (byte) 0xB1; // q9i in cai.java:32 / k.java:268-277
    public static final byte CMD_AUTO_HR_READ = (byte) 0xB5;
    public static final byte CMD_V2_HEALTH_COUNTS = (byte) 0xF3;

    public static final byte GROUP_SETTINGS = 0x03;
    public static final byte CMD_SET_TIME = 0x01;
    public static final byte CMD_USER_PROFILE_WRITE = 0x10; // TGSetBasicInfoCommand in cai.java:60
    public static final byte CMD_AUTO_HR_WRITE = 0x25;

    // Auto heart-rate mode values from dv3.java (0x88 = enabled, 0x55 = disabled)
    public static final int AUTO_HR_MODE_ENABLED = 0x88;
    public static final int AUTO_HR_MODE_DISABLED = 0x55;

    public static final byte GROUP_BIND = 0x04;
    public static final byte GROUP_BIND_ALT = 0x0B; // used when productId == 1
    public static final byte CMD_BIND_INIT = 0x01;
    public static final byte CMD_BIND_AUTH = 0x05;
    public static final byte BIND_FLAG = (byte) 0xF3;

    public static final byte GROUP_NOTIFY = 0x05;
    public static final byte CMD_CALL_NOTIFY = 0x01;

    public static final byte GROUP_HEALTH = 0x08;
    public static final byte CMD_HEALTH_START = 0x01;
    public static final byte CMD_HEALTH_FINISH = 0x02;
    public static final byte CMD_HEALTH_STEPS = 0x03;
    public static final byte CMD_HEALTH_SLEEP = 0x04;
    public static final byte CMD_HEALTH_STEPS_ALT = 0x05;
    public static final byte CMD_HEALTH_SLEEP_ALT = 0x06;
    public static final byte CMD_HEALTH_HR = 0x07;
    public static final byte CMD_HEALTH_HR_ALT = 0x08;
    public static final byte CMD_HEALTH_END_STREAM = (byte) 0xEE;

    // Sleep stage codes from CoreSleepMode.tgConversion
    public static final int SLEEP_AWAKE = 1;
    public static final int SLEEP_LIGHT = 2;
    public static final int SLEEP_DEEP = 3;
    public static final int SLEEP_REM = 4;

    // Capability bits in 0x02 0x09 response
    public static final int CAP_09_INVERT_TEXT_OFFSET = 8;
    public static final int CAP_09_INVERT_TEXT_MASK = 0x02;
    public static final int CAP_09_SINGLE_CALL_OFFSET = 11;
    public static final int CAP_09_SINGLE_CALL_MASK = 0x10;

    private static final int PROTOCOL_V2_CAPS_THRESHOLD = 777;
    private static final int PROTOCOL_APP_ICON_THRESHOLD = 768;
    private static final int PROTOCOL_TZ_V3_WRAP_THRESHOLD = 787;
    private static final int MAX_V2_NOTIFICATION_PAYLOAD = 749;
    private static final int MAX_CALL_TEXT_CHARS = 64;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private TouchGuiProtocol() {
    }

    public static final class DeviceInfo {
        public final int productId;
        public final int versionCode;
        public final int runMode;
        public final int batteryStatus;
        public final int batteryEnergy;
        public final boolean paired;
        public final int platform;
        public final int protocolVersion;

        DeviceInfo(int productId, int versionCode, int runMode, int batteryStatus,
                   int batteryEnergy, boolean paired, int platform, int protocolVersion) {
            this.productId = productId;
            this.versionCode = versionCode;
            this.runMode = runMode;
            this.batteryStatus = batteryStatus;
            this.batteryEnergy = batteryEnergy;
            this.paired = paired;
            this.platform = platform;
            this.protocolVersion = protocolVersion;
        }
    }

    public static final class BindResult {
        public final int resultCode;
        @Nullable
        public final byte[] challenge;

        BindResult(int resultCode, @Nullable byte[] challenge) {
            this.resultCode = resultCode;
            this.challenge = challenge;
        }
    }

    public static final class BatteryInfo {
        public final int type;
        public final int voltageRaw;
        public final int status;
        public final int level;
        @Nullable
        public final GregorianCalendar lastCharging;

        BatteryInfo(int type, int voltageRaw, int status, int level,
                    @Nullable GregorianCalendar lastCharging) {
            this.type = type;
            this.voltageRaw = voltageRaw;
            this.status = status;
            this.level = level;
            this.lastCharging = lastCharging;
        }
    }

    public static final class HealthCounts {
        public final int stepDays;
        public final int sleepDays;
        public final int heartRateDays;
        public final int bpDays;

        HealthCounts(int stepDays, int sleepDays, int heartRateDays, int bpDays) {
            this.stepDays = stepDays;
            this.sleepDays = sleepDays;
            this.heartRateDays = sleepRateOrZero(heartRateDays);
            this.bpDays = bpDays;
        }

        private static int sleepRateOrZero(int v) {
            return Math.max(0, v);
        }
    }

    public static final class StepTotals {
        public final int totalSteps;
        public final int totalCalories;
        public final int totalDistance;
        public final int totalActiveTime;

        StepTotals(int totalSteps, int totalCalories, int totalDistance, int totalActiveTime) {
            this.totalSteps = totalSteps;
            this.totalCalories = totalCalories;
            this.totalDistance = totalDistance;
            this.totalActiveTime = totalActiveTime;
        }
    }

    public static final class StepHeader {
        public final int year;
        public final int month;
        public final int day;
        public final int minuteOffset;
        public final int perMinute;
        public final int itemCount;
        public final int packetCount;

        StepHeader(int year, int month, int day, int minuteOffset, int perMinute,
                   int itemCount, int packetCount) {
            this.year = year;
            this.month = month;
            this.day = day;
            this.minuteOffset = minuteOffset;
            this.perMinute = perMinute;
            this.itemCount = itemCount;
            this.packetCount = packetCount;
        }
    }

    public static final class StepSlot {
        public final int mode;
        public final int steps;
        public final int activeMinutes;
        public final int calories;
        public final int distanceMeters;

        StepSlot(int mode, int steps, int activeMinutes, int calories, int distanceMeters) {
            this.mode = mode;
            this.steps = steps;
            this.activeMinutes = activeMinutes;
            this.calories = calories;
            this.distanceMeters = distanceMeters;
        }
    }

    public static final class SleepHeader {
        public final int year;
        public final int month;
        public final int day;
        public final int endHour;
        public final int endMinute;
        public final int totalMinutes;
        public final int itemCount;

        SleepHeader(int year, int month, int day, int endHour, int endMinute,
                    int totalMinutes, int itemCount) {
            this.year = year;
            this.month = month;
            this.day = day;
            this.endHour = endHour;
            this.endMinute = endMinute;
            this.totalMinutes = totalMinutes;
            this.itemCount = itemCount;
        }
    }

    public static final class SleepTotals {
        public final int lightCount;
        public final int deepCount;
        public final int awakeCount;
        public final int lightMinutes;
        public final int deepMinutes;
        public final int sleepScore;
        public final int remCount;
        public final int remMinutes;

        SleepTotals(int lightCount, int deepCount, int awakeCount, int lightMinutes,
                    int deepMinutes, int sleepScore, int remCount, int remMinutes) {
            this.lightCount = lightCount;
            this.deepCount = deepCount;
            this.awakeCount = awakeCount;
            this.lightMinutes = lightMinutes;
            this.deepMinutes = deepMinutes;
            this.sleepScore = sleepScore;
            this.remCount = remCount;
            this.remMinutes = remMinutes;
        }
    }

    public static final class SleepStage {
        public final int stage;
        public final int durationMinutes;

        SleepStage(int stage, int durationMinutes) {
            this.stage = stage;
            this.durationMinutes = durationMinutes;
        }
    }

    public static final class UserProfile {
        public final int heightCm;
        public final int weightKg;
        public final int gender; // 1 = male, 0 = female (q4a.java:108)
        public final int birthYear;
        public final int birthMonth; // 1..12
        public final int birthDay;   // 1..31

        UserProfile(int heightCm, int weightKg, int gender, int birthYear, int birthMonth, int birthDay) {
            this.heightCm = heightCm;
            this.weightKg = weightKg;
            this.gender = gender;
            this.birthYear = birthYear;
            this.birthMonth = birthMonth;
            this.birthDay = birthDay;
        }
    }

    public static final class HrHeader {
        public final int year;
        public final int month;
        public final int day;
        public final int minuteOffset;
        public final int silentHr;
        public final int itemCount;

        HrHeader(int year, int month, int day, int minuteOffset, int silentHr, int itemCount) {
            this.year = year;
            this.month = month;
            this.day = day;
            this.minuteOffset = minuteOffset;
            this.silentHr = silentHr;
            this.itemCount = itemCount;
        }
    }

    public static final class HrEntry {
        public final int deltaMinutes;
        public final int bpm;

        HrEntry(int deltaMinutes, int bpm) {
            this.deltaMinutes = deltaMinutes;
            this.bpm = bpm;
        }
    }

    public static final class AutoHrConfig {
        public final int mode;
        public final boolean hasRange;
        public final int startHour;
        public final int startMinute;
        public final int stopHour;
        public final int stopMinute;
        public final int intervalMinutes;

        AutoHrConfig(int mode, boolean hasRange, int startHour, int startMinute,
                     int stopHour, int stopMinute, int intervalMinutes) {
            this.mode = mode;
            this.hasRange = hasRange;
            this.startHour = startHour;
            this.startMinute = startMinute;
            this.stopHour = stopHour;
            this.stopMinute = stopMinute;
            this.intervalMinutes = intervalMinutes;
        }
    }

    @NonNull
    public static String toHex(@Nullable final byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        final char[] out = new char[data.length * 3 - 1];
        for (int i = 0; i < data.length; i++) {
            final int v = data[i] & 0xFF;
            final int p = i * 3;
            out[p] = HEX[v >>> 4];
            out[p + 1] = HEX[v & 0x0F];
            if (i + 1 < data.length) {
                out[p + 2] = ' ';
            }
        }
        return new String(out);
    }

    /**
     * CRC-16/CCITT-FALSE: poly=0x1021, init=0xFFFF, refin=false, refout=false, xorout=0x0000.
     * Check vector: "123456789" -> 0x29B1.
     */
    public static int crc16CcittFalse(@NonNull final byte[] data, final int length) {
        int crc = 0xFFFF;
        final int n = Math.min(length, data.length);
        for (int i = 0; i < n; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x8000) != 0) {
                    crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                } else {
                    crc = (crc << 1) & 0xFFFF;
                }
            }
        }
        return crc & 0xFFFF;
    }

    @NonNull
    public static byte[] invertBytes(@NonNull final byte[] input) {
        final byte[] out = new byte[input.length];
        for (int i = 0; i < input.length; i++) {
            out[i] = (byte) (~input[i] & 0xFF);
        }
        return out;
    }

    @NonNull
    public static byte[] truncateUtf8(@Nullable final String text, final int maxBytes) {
        if (text == null || text.isEmpty() || maxBytes <= 0) {
            return new byte[0];
        }
        final byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return utf8;
        }
        int end = maxBytes;
        // Avoid splitting a multi-byte UTF-8 sequence
        while (end > 0 && (utf8[end] & 0xC0) == 0x80) {
            end--;
        }
        return Arrays.copyOf(utf8, end);
    }

    @NonNull
    private static byte[] truncateChars(@Nullable final String text, final int maxChars) {
        if (text == null || text.isEmpty() || maxChars <= 0) {
            return new byte[0];
        }
        final String clipped = text.length() > maxChars ? text.substring(0, maxChars) : text;
        return clipped.getBytes(StandardCharsets.UTF_8);
    }

    // --- V1 Handshake & Core Commands (channel 2 -> 0x27F1) ---

    @NonNull
    public static byte[] getDeviceInfo() {
        return new byte[]{GROUP_INFO, CMD_DEVICE_INFO};
    }

    @NonNull
    public static byte[] getCapabilities(final int protocolVersion) {
        final byte cmd = protocolVersion < PROTOCOL_V2_CAPS_THRESHOLD ? CMD_CAPS_LEGACY : CMD_CAPS_EXTENDED;
        return new byte[]{GROUP_INFO, cmd};
    }

    @NonNull
    public static byte[] getBtMac() {
        return new byte[]{GROUP_INFO, CMD_BT_MAC};
    }

    @NonNull
    public static byte[] getBattery() {
        return new byte[]{GROUP_INFO, CMD_BATTERY};
    }

    @NonNull
    public static byte[] getSerialNumber() {
        return new byte[]{GROUP_INFO, CMD_SERIAL_NUMBER};
    }

    /**
     * Reads watch user profile (02 B1 on 0x27F1), matching cai.java:32 and k.java:268-277.
     */
    @NonNull
    public static byte[] getUserProfile() {
        return new byte[]{GROUP_INFO, CMD_USER_PROFILE_READ};
    }

    /**
     * Writes watch user profile (03 10 on 0x27F1), matching TGSetBasicInfoCommand in cai.java:59-67.
     */
    @NonNull
    public static byte[] setUserProfile(final int heightCm,
                                        final int weightKg,
                                        final boolean male,
                                        final int birthYear,
                                        final int birthMonth,
                                        final int birthDay) {
        final ByteBuffer buf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(GROUP_SETTINGS);
        buf.put(CMD_USER_PROFILE_WRITE);
        buf.put((byte) Math.max(0, Math.min(255, heightCm)));
        buf.putShort((short) Math.max(0, Math.min(65535, weightKg)));
        buf.put((byte) (male ? 1 : 0));
        buf.putShort((short) birthYear);
        buf.put((byte) Math.max(1, Math.min(12, birthMonth)));
        buf.put((byte) Math.max(1, Math.min(31, birthDay)));
        return buf.array();
    }

    @NonNull
    public static byte[] getAutoHrConfig() {
        return new byte[]{GROUP_INFO, CMD_AUTO_HR_READ};
    }

    /**
     * Auto heart-rate monitoring config (03 25 on 0x27F1), matching y8i.java:426-428 and dv3.java:118-149.
     */
    @NonNull
    public static byte[] setAutoHrConfig(final boolean enabled,
                                         final int startHour,
                                         final int startMinute,
                                         final int stopHour,
                                         final int stopMinute,
                                         final int intervalMinutes) {
        return new byte[]{
                GROUP_SETTINGS,
                CMD_AUTO_HR_WRITE,
                (byte) (enabled ? AUTO_HR_MODE_ENABLED : AUTO_HR_MODE_DISABLED),
                (byte) (enabled ? 1 : 0),
                (byte) (startHour & 0xFF),
                (byte) (startMinute & 0xFF),
                (byte) (stopHour & 0xFF),
                (byte) (stopMinute & 0xFF),
                (byte) (Math.max(0, Math.min(255, intervalMinutes)) & 0xFF)
        };
    }

    @NonNull
    public static byte[] bindRequest(final int productId) {
        final byte group = productId == 1 ? GROUP_BIND_ALT : GROUP_BIND;
        return new byte[]{group, CMD_BIND_INIT, BIND_FLAG, 0x00, 0x00, 0x00};
    }

    /**
     * Local challenge transform matching TouchGUI bind step 2:
     * out[0..5] = challenge[6..11], out[6..11] = challenge[0..5] ^ challenge[6..11].
     */
    @NonNull
    public static byte[] computeBindResponse(@NonNull final byte[] challenge) {
        final int half = challenge.length / 2;
        final byte[] out = new byte[challenge.length];
        for (int i = 0; i < half; i++) {
            final byte lo = challenge[i];
            final byte hi = challenge[i + half];
            out[i] = hi;
            out[i + half] = (byte) (lo ^ hi);
        }
        return out;
    }

    @NonNull
    public static byte[] bindChallengeResponse(final int productId, @NonNull final byte[] challenge) {
        if (challenge.length < 12) {
            throw new IllegalArgumentException("Expected at least 12-byte challenge, got " + challenge.length);
        }
        final byte[] transformed = computeBindResponse(Arrays.copyOf(challenge, 12));
        final byte group = productId == 1 ? GROUP_BIND_ALT : GROUP_BIND;
        final ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(group);
        buf.put(CMD_BIND_AUTH);
        buf.put((byte) 0x0C);
        buf.put((byte) 0x01);
        buf.put(transformed);
        // Trailing 4 bytes remain zero-filled.
        return buf.array();
    }

    @NonNull
    public static byte[] setTime(@NonNull final Calendar calendar,
                                 final int protocolVersion,
                                 final int productId) {
        final ByteBuffer buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(GROUP_SETTINGS);
        buf.put(CMD_SET_TIME);
        buf.putShort((short) calendar.get(Calendar.YEAR));
        buf.put((byte) (calendar.get(Calendar.MONTH) + 1));
        buf.put((byte) calendar.get(Calendar.DAY_OF_MONTH));
        buf.put((byte) calendar.get(Calendar.HOUR_OF_DAY));
        buf.put((byte) calendar.get(Calendar.MINUTE));
        buf.put((byte) calendar.get(Calendar.SECOND));
        int weekday = calendar.get(Calendar.DAY_OF_WEEK) - 2; // Monday = 0 .. Sunday = 6
        if (weekday < 0) {
            weekday = 6;
        }
        buf.put((byte) weekday);
        buf.putInt(0);
        final boolean isV3 = ((protocolVersion & 0xFF00) >> 8) == 3 || productId == 506;
        if (isV3) {
            int tzOffsetMinutes = calendar.getTimeZone().getRawOffset() / 60000;
            if (protocolVersion < PROTOCOL_TZ_V3_WRAP_THRESHOLD && tzOffsetMinutes <= 0) {
                tzOffsetMinutes += 1440;
            }
            buf.putShort((short) tzOffsetMinutes);
        } else {
            buf.putShort((short) 0);
        }
        return buf.array();
    }

    @NonNull
    public static List<byte[]> buildCallNotification(@Nullable final String phoneNumber,
                                                       @Nullable final String contactName,
                                                       final boolean invertText,
                                                       final boolean singlePacket,
                                                       final int maxWriteLen) {
        byte[] numBytes = truncateChars(phoneNumber, MAX_CALL_TEXT_CHARS);
        byte[] nameBytes = truncateChars(contactName, MAX_CALL_TEXT_CHARS);
        if (invertText) {
            numBytes = invertBytes(numBytes);
            nameBytes = invertBytes(nameBytes);
        }
        final ByteBuffer payload = ByteBuffer.allocate(2 + numBytes.length + nameBytes.length);
        payload.put((byte) numBytes.length);
        payload.put((byte) nameBytes.length);
        payload.put(numBytes);
        payload.put(nameBytes);
        final byte[] raw = payload.array();

        final List<byte[]> packets = new ArrayList<>();
        if (singlePacket) {
            final byte[] pkt = new byte[2 + raw.length];
            pkt[0] = GROUP_NOTIFY;
            pkt[1] = CMD_CALL_NOTIFY;
            System.arraycopy(raw, 0, pkt, 2, raw.length);
            packets.add(pkt);
            return packets;
        }

        final int chunkPayload = Math.max(1, maxWriteLen - 4);
        final int total = Math.max(1, (raw.length + chunkPayload - 1) / chunkPayload);
        for (int idx = 0; idx < total; idx++) {
            final int start = idx * chunkPayload;
            final int len = Math.min(chunkPayload, raw.length - start);
            final byte[] pkt = new byte[4 + len];
            pkt[0] = GROUP_NOTIFY;
            pkt[1] = CMD_CALL_NOTIFY;
            pkt[2] = (byte) total;
            pkt[3] = (byte) (idx + 1);
            System.arraycopy(raw, start, pkt, 4, len);
            packets.add(pkt);
        }
        return packets;
    }

    // --- V2 Framed App Notification (channel 1 -> 0x27F6) ---

    @NonNull
    public static List<byte[]> buildAppNotification(@Nullable final String appName,
                                                      @Nullable final String title,
                                                      @Nullable final String content,
                                                      int appType,
                                                      final int protocolVersion,
                                                      final boolean invertText,
                                                      final int seqId,
                                                      final int maxWriteLen) {
        if (protocolVersion > 0 && protocolVersion < PROTOCOL_APP_ICON_THRESHOLD) {
            if (appType >= 48 || (appType >= 26 && appType <= 31)) {
                appType = 0x80;
            }
        }
        byte[] appBytes = appName != null && !appName.isEmpty() ? appName.getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (appBytes.length > 0 && invertText) {
            appBytes = invertBytes(appBytes);
        }
        int totalLen = 7 + (appBytes.length > 0 ? 5 + appBytes.length : 0);

        byte[] titleBytes = title != null && !title.isEmpty() ? title.getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (titleBytes.length > 0 && invertText) {
            titleBytes = invertBytes(titleBytes);
        }
        totalLen += titleBytes.length > 0 ? 5 + titleBytes.length : 0;

        byte[] bodyBytes = new byte[0];
        if (content != null && !content.isEmpty()) {
            final int remaining = Math.max(0, MAX_V2_NOTIFICATION_PAYLOAD - totalLen - 5);
            bodyBytes = truncateUtf8(content, remaining);
            if (bodyBytes.length > 0 && invertText) {
                bodyBytes = invertBytes(bodyBytes);
            }
            if (bodyBytes.length > 0) {
                totalLen += 5 + bodyBytes.length;
            }
        }

        final ByteBuffer body = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
        body.put((byte) 0);
        body.put((byte) 0);
        body.put((byte) (appBytes.length > 0 ? 1 : 0));
        body.put((byte) (titleBytes.length > 0 ? 1 : 0));
        body.put((byte) (bodyBytes.length > 0 ? 1 : 0));
        body.put((byte) appType);
        body.put((byte) 0);
        if (appBytes.length > 0) {
            body.put((byte) 0);
            body.putInt(appBytes.length);
            body.put(appBytes);
        }
        if (titleBytes.length > 0) {
            body.put((byte) 0);
            body.putInt(titleBytes.length);
            body.put(titleBytes);
        }
        if (bodyBytes.length > 0) {
            body.put((byte) 0);
            body.putInt(bodyBytes.length);
            body.put(bodyBytes);
        }

        return wrapV2Frame(V2_CMD_APP_NOTIFICATION, seqId, body.array(), maxWriteLen);
    }

    @NonNull
    public static List<byte[]> wrapV2Frame(final short opcode,
                                           final int seqId,
                                           @Nullable final byte[] payload,
                                           final int maxWriteLen) {
        final int payloadLen = payload != null ? payload.length : 0;
        final ByteBuffer inner = ByteBuffer.allocate(payloadLen + 13).order(ByteOrder.LITTLE_ENDIAN);
        inner.put(V2_MAGIC);
        inner.put(V2_VERSION);
        inner.putShort((short) (payloadLen + 11));
        inner.putShort(opcode);
        inner.putShort((short) seqId);
        if (payloadLen > 0) {
            inner.put(payload);
        }
        final int crc = crc16CcittFalse(inner.array(), inner.position());
        inner.putShort((short) crc);
        final byte[] frame = inner.array();

        final int sliceMax = Math.max(1, maxWriteLen - 1);
        final List<byte[]> chunks = new ArrayList<>();
        for (int off = 0; off < frame.length; off += sliceMax) {
            final int len = Math.min(sliceMax, frame.length - off);
            final byte[] pkt = new byte[1 + len];
            pkt[0] = V2_FRAME_PREFIX;
            System.arraycopy(frame, off, pkt, 1, len);
            chunks.add(pkt);
        }
        return chunks;
    }

    /**
     * V2 framed music metadata & playback state (opcode 0x000A on 0x27F6), matching gx9.java.
     * Note: gx9.java allocates a default (big-endian) 73-byte inner payload.
     */
    @NonNull
    public static List<byte[]> buildMusicSync(final boolean isPlaying,
                                              @Nullable final String title,
                                              final int maxVolume,
                                              final int currentVolume,
                                              final int seqId,
                                              final int maxWriteLen) {
        final ByteBuffer payload = ByteBuffer.allocate(73); // big-endian, matches gx9.java
        payload.put((byte) (isPlaying ? 1 : 0));
        payload.putShort((short) 0);
        payload.putShort((short) 0);
        final byte[] titleBuf = new byte[64];
        int titleLen = 0;
        if (title != null && !title.isEmpty()) {
            final byte[] utf8 = title.getBytes(StandardCharsets.UTF_8);
            titleLen = Math.min(utf8.length, 64);
            System.arraycopy(utf8, 0, titleBuf, 0, titleLen);
        }
        payload.putShort((short) titleLen);
        payload.put(titleBuf);
        payload.put((byte) (maxVolume & 0xFF));
        payload.put((byte) (currentVolume & 0xFF));
        return wrapV2Frame(V2_CMD_MUSIC_SYNC, seqId, payload.array(), maxWriteLen);
    }

    // --- Health Sync Commands (channel 1 -> 0x27F6) ---

    @NonNull
    public static byte[] getV2HealthCounts() {
        return new byte[]{GROUP_INFO, CMD_V2_HEALTH_COUNTS};
    }

    @NonNull
    public static byte[] startHealthSync() {
        return new byte[]{GROUP_HEALTH, CMD_HEALTH_START};
    }

    @NonNull
    public static byte[] readSteps(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_STEPS_ALT : CMD_HEALTH_STEPS, 0x01};
    }

    @NonNull
    public static byte[] ackSteps(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_STEPS_ALT : CMD_HEALTH_STEPS, 0x02};
    }

    @NonNull
    public static byte[] readSleep(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_SLEEP_ALT : CMD_HEALTH_SLEEP, 0x01};
    }

    @NonNull
    public static byte[] ackSleep(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_SLEEP_ALT : CMD_HEALTH_SLEEP, 0x02};
    }

    @NonNull
    public static byte[] readHeartRate(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_HR_ALT : CMD_HEALTH_HR, 0x01};
    }

    @NonNull
    public static byte[] ackHeartRate(final boolean alternate) {
        return new byte[]{GROUP_HEALTH, alternate ? CMD_HEALTH_HR_ALT : CMD_HEALTH_HR, 0x02};
    }

    @NonNull
    public static byte[] finishHealthSync() {
        return new byte[]{GROUP_HEALTH, CMD_HEALTH_FINISH};
    }

    // --- Response Parsers ---

    @Nullable
    public static DeviceInfo parseDeviceInfo(@NonNull final byte[] data) {
        if (data.length < 13 || data[0] != GROUP_INFO || data[1] != CMD_DEVICE_INFO) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(2);
        final int productId = buf.getShort() & 0xFFFF;     // [2..3] id
        final int versionCode = buf.get() & 0xFF;          // [4] versionCode
        final int runMode = buf.get() & 0xFF;              // [5] runMode
        final int batteryStatus = buf.get() & 0xFF;        // [6] batteryStatus
        final int batteryEnergy = buf.get() & 0xFF;        // [7] energe
        final boolean paired = (buf.get() & 0xFF) == 1;    // [8] pairFlag
        buf.get();                                         // [9] rebootFlag
        buf.get();                                         // [10] hasDetailVersion
        buf.get();                                         // [11] bindConfirm
        final int platform = buf.get() & 0xFF;             // [12] platform
        if (buf.remaining() >= 1) {
            buf.get();                                     // [13] resFlag
        }
        final int protocolVersion = buf.remaining() >= 2 ? (buf.getShort() & 0xFFFF) : 0; // [14..15]
        return new DeviceInfo(productId, versionCode, runMode, batteryStatus, batteryEnergy, paired, platform, protocolVersion);
    }

    @Nullable
    public static BindResult parseBindResult(@NonNull final byte[] data) {
        if (data.length < 5) {
            return null;
        }
        if ((data[0] != GROUP_BIND && data[0] != GROUP_BIND_ALT) || data[1] != CMD_BIND_INIT) {
            return null;
        }
        final int resultCode = data[2] & 0xFF;
        final int len = data[3] & 0xFF;
        byte[] challenge = null;
        if (len > 0 && data.length >= 5 + len) {
            challenge = Arrays.copyOfRange(data, 5, 5 + len);
        }
        return new BindResult(resultCode, challenge);
    }

    @Nullable
    public static BatteryInfo parseBatteryInfo(@NonNull final byte[] data) {
        if (data.length < 7 || data[0] != GROUP_INFO || data[1] != CMD_BATTERY) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(2);
        final int type = buf.get() & 0xFF;
        final int voltageRaw = buf.getShort() & 0xFFFF;
        final int status = buf.get() & 0xFF;
        final int level = buf.get() & 0xFF;
        GregorianCalendar lastCharging = null;
        if (buf.remaining() >= 7) {
            final int year = buf.getShort() & 0xFFFF;
            final int month = buf.get() & 0xFF;
            final int day = buf.get() & 0xFF;
            final int hour = buf.get() & 0xFF;
            final int minute = buf.get() & 0xFF;
            final int second = buf.get() & 0xFF;
            if (year != 0 || month != 0 || day != 0 || hour != 0 || minute != 0 || second != 0) {
                lastCharging = new GregorianCalendar(year, Math.max(0, month - 1), day, hour, minute, second);
            }
        }
        return new BatteryInfo(type, voltageRaw, status, level, lastCharging);
    }

    @Nullable
    public static HealthCounts parseHealthCounts(@NonNull final byte[] data) {
        if (data.length < 8 || data[0] != GROUP_HEALTH || data[1] != CMD_HEALTH_START) {
            return null;
        }
        return new HealthCounts(data[4] & 0xFF, data[5] & 0xFF, data[6] & 0xFF, data[7] & 0xFF);
    }

    @Nullable
    public static StepTotals parseStepTotalsPacket(@NonNull final byte[] data) {
        if (data.length < 20 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_STEPS && data[1] != CMD_HEALTH_STEPS_ALT)
                || (data[2] & 0xFF) != 2) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        return new StepTotals(buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt());
    }

    @Nullable
    public static StepHeader parseStepHeaderPacket(@NonNull final byte[] data) {
        if (data.length < 13 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_STEPS && data[1] != CMD_HEALTH_STEPS_ALT)
                || (data[2] & 0xFF) != 1) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        final int year = buf.getShort() & 0xFFFF;
        final int month = buf.get() & 0xFF;
        final int day = buf.get() & 0xFF;
        if (year == 0 && month == 0 && day == 0) {
            return null;
        }
        final int minuteOffset = buf.getShort() & 0xFFFF;
        final int perMinute = buf.get() & 0xFF;
        final int itemCount = buf.get() & 0xFF;
        final int packetCount = buf.get() & 0xFF;
        return new StepHeader(year, month, day, minuteOffset, perMinute, itemCount, packetCount);
    }

    /**
     * Parses 5-byte packed step slots (seq >= 3) matching qtl.java and verified live on FT_A9505_F5F1:
     * steps=u12, activeMinutes=u4, calories=u10, distanceMeters=u12.
     */
    @NonNull
    public static List<StepSlot> parseStepDataPacket(@NonNull final byte[] data) {
        final List<StepSlot> slots = new ArrayList<>();
        if (data.length < 9 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_STEPS && data[1] != CMD_HEALTH_STEPS_ALT)
                || (data[2] & 0xFF) < 3) {
            return slots;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        final int payloadLen = data[3] & 0xFF;
        final int limit = Math.min(data.length, 4 + payloadLen);
        while (buf.position() + 5 <= limit) {
            final int i3 = buf.getShort() & 0xFFFF;
            final int i4 = buf.getShort() & 0xFFFF;
            final int i5 = buf.get() & 0xFF;
            final int mode = i3 & 0x03;
            final int steps = (i3 >> 2) & 0x0FFF;
            final int activeMinutes = ((i3 & 0xC000) >> 14) | ((i4 & 0x03) << 2);
            final int calories = (i4 & 0x0FFC) >> 2;
            final int distanceMeters = (i5 << 4) | ((i4 & 0xF000) >> 12);
            slots.add(new StepSlot(mode, steps, activeMinutes, calories, distanceMeters));
        }
        return slots;
    }

    @Nullable
    public static SleepHeader parseSleepHeaderPacket(@NonNull final byte[] data) {
        if (data.length < 13 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_SLEEP && data[1] != CMD_HEALTH_SLEEP_ALT)
                || (data[2] & 0xFF) != 1) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        final int year = buf.getShort() & 0xFFFF;
        final int month = buf.get() & 0xFF;
        final int day = buf.get() & 0xFF;
        if (year == 0 && month == 0 && day == 0) {
            return null;
        }
        final int endHour = buf.get() & 0xFF;
        final int endMinute = buf.get() & 0xFF;
        final int totalMinutes = buf.getShort() & 0xFFFF;
        final int itemCount = buf.get() & 0xFF;
        return new SleepHeader(year, month, day, endHour, endMinute, totalMinutes, itemCount);
    }

    /**
     * Parses sleep summary packet (seq == 2) matching snl.java:70-89 and pai.java.
     */
    @Nullable
    public static SleepTotals parseSleepTotalsPacket(@NonNull final byte[] data) {
        if (data.length < 15 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_SLEEP && data[1] != CMD_HEALTH_SLEEP_ALT)
                || (data[2] & 0xFF) != 2) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        final int lightCount = buf.get() & 0xFF;
        final int deepCount = buf.get() & 0xFF;
        final int awakeCount = buf.get() & 0xFF;
        final int lightMinutes = buf.getShort() & 0xFFFF;
        final int deepMinutes = buf.getShort() & 0xFFFF;
        final int sleepScore = buf.get() & 0xFF;
        final int remCount = buf.get() & 0xFF;
        final int remMinutes = buf.getShort() & 0xFFFF;
        return new SleepTotals(lightCount, deepCount, awakeCount, lightMinutes,
                deepMinutes, sleepScore, remCount, remMinutes);
    }

    /**
     * Computes sleep start epoch in milliseconds matching wdm.java:229-236
     * (endHour:endMinute on header date minus totalMinutes).
     */
    public static long computeSleepStartMillis(@NonNull final SleepHeader header,
                                               @NonNull final TimeZone timeZone) {
        final Calendar cal = Calendar.getInstance(timeZone);
        cal.set(header.year, Math.max(0, header.month - 1), header.day, header.endHour, header.endMinute, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.MINUTE, -header.totalMinutes);
        return cal.getTimeInMillis();
    }

    @Nullable
    public static UserProfile parseUserProfile(@NonNull final byte[] data) {
        if (data.length < 10 || data[0] != GROUP_INFO || data[1] != CMD_USER_PROFILE_READ) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(2);
        final int heightCm = buf.get() & 0xFF;
        final int weightKg = buf.getShort() & 0xFFFF;
        final int gender = buf.get() & 0xFF;
        final int birthYear = buf.getShort() & 0xFFFF;
        final int birthMonth = buf.get() & 0xFF;
        final int birthDay = buf.get() & 0xFF;
        return new UserProfile(heightCm, weightKg, gender, birthYear, birthMonth, birthDay);
    }

    @NonNull
    public static List<SleepStage> parseSleepDataPacket(@NonNull final byte[] data) {
        final List<SleepStage> stages = new ArrayList<>();
        if (data.length < 6 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_SLEEP && data[1] != CMD_HEALTH_SLEEP_ALT)
                || (data[2] & 0xFF) < 3) {
            return stages;
        }
        final int payloadLen = data[3] & 0xFF;
        final int limit = Math.min(data.length, 4 + payloadLen);
        for (int pos = 4; pos + 2 <= limit; pos += 2) {
            final int stage = data[pos] & 0xFF;
            final int duration = data[pos + 1] & 0xFF;
            if (duration > 0) {
                stages.add(new SleepStage(stage, duration));
            }
        }
        return stages;
    }

    @Nullable
    public static HrHeader parseHrHeaderPacket(@NonNull final byte[] data) {
        if (data.length < 13 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_HR && data[1] != CMD_HEALTH_HR_ALT)
                || (data[2] & 0xFF) != 1) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        final int year = buf.getShort() & 0xFFFF;
        final int month = buf.get() & 0xFF;
        final int day = buf.get() & 0xFF;
        if (year == 0 && month == 0 && day == 0) {
            return null;
        }
        final int minuteOffset = buf.getShort() & 0xFFFF;
        final int silentHr = buf.get() & 0xFF;
        final int itemCount = buf.getShort() & 0xFFFF;
        return new HrHeader(year, month, day, minuteOffset, silentHr, itemCount);
    }

    @Nullable
    public static AutoHrConfig parseAutoHrConfig(@NonNull final byte[] data) {
        if (data.length < 9 || data[0] != GROUP_INFO || data[1] != CMD_AUTO_HR_READ) {
            return null;
        }
        return new AutoHrConfig(
                data[2] & 0xFF,
                (data[3] & 0xFF) == 1,
                data[4] & 0xFF,
                data[5] & 0xFF,
                data[6] & 0xFF,
                data[7] & 0xFF,
                data[8] & 0xFF
        );
    }

    @NonNull
    public static List<HrEntry> parseHrDataPacket(@NonNull final byte[] data) {
        final List<HrEntry> entries = new ArrayList<>();
        if (data.length < 6 || data[0] != GROUP_HEALTH
                || (data[1] != CMD_HEALTH_HR && data[1] != CMD_HEALTH_HR_ALT)
                || (data[2] & 0xFF) < 3) {
            return entries;
        }
        final int payloadLen = data[3] & 0xFF;
        final int limit = Math.min(data.length, 4 + payloadLen);
        for (int pos = 4; pos + 2 <= limit; pos += 2) {
            entries.add(new HrEntry(data[pos] & 0xFF, data[pos + 1] & 0xFF));
        }
        return entries;
    }
}
