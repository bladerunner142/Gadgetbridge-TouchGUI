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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

public class TouchGuiProtocolTest {

    @Test
    public void testCrc16CcittFalseCheckVector() {
        final byte[] vector = "123456789".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0x29B1, TouchGuiProtocol.crc16CcittFalse(vector, vector.length));
    }

    @Test
    public void testComputeBindResponse() {
        final byte[] challenge = new byte[]{
                0x01, 0x02, 0x03, 0x04, 0x05, 0x06,
                0x11, 0x22, 0x33, 0x44, 0x55, 0x66
        };
        final byte[] expected = new byte[]{
                0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
                0x10, 0x20, 0x30, 0x40, 0x50, 0x60
        };
        assertArrayEquals(expected, TouchGuiProtocol.computeBindResponse(challenge));

        final byte[] pkt = TouchGuiProtocol.bindChallengeResponse(2, challenge);
        assertEquals(20, pkt.length);
        assertEquals(0x04, pkt[0]);
        assertEquals(0x05, pkt[1]);
        assertEquals(0x0C, pkt[2]);
        assertEquals(0x01, pkt[3]);
        final byte[] pktAlt = TouchGuiProtocol.bindChallengeResponse(1, challenge);
        assertEquals(0x0B, pktAlt[0]);
    }

    @Test
    public void testSetTimeExampleVector() {
        final Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("GMT+05:30"));
        cal.set(2026, Calendar.DECEMBER, 25, 13, 17, 0);
        cal.set(Calendar.MILLISECOND, 0);

        final byte[] expected = new byte[]{
                0x03, 0x01,
                (byte) 0xEA, 0x07,
                0x0C, 0x19,
                0x0D, 0x11, 0x00,
                0x04,
                0x00, 0x00, 0x00, 0x00,
                0x4A, 0x01
        };
        assertArrayEquals(expected, TouchGuiProtocol.setTime(cal, 0x0313, 0));
    }

    @Test
    public void testParseDeviceInfoMatchesAamOffsets() {
        // [0..1]=02 01, [2..3]=productId(506=0x01FA), [4]=version(12), [5]=runMode(1),
        // [6]=batStatus(2), [7]=batEnergy(88), [8]=pairFlag(1), [9]=rebootFlag(0),
        // [10]=hasDetail(1), [11]=bindConfirm(0), [12]=platform(7), [13]=resFlag(3),
        // [14..15]=protocolVersion(787=0x0313)
        final byte[] packet = new byte[]{
                0x02, 0x01,
                (byte) 0xFA, 0x01,
                12, 1, 2, 88,
                1, 0, 1, 0,
                7, 3,
                0x13, 0x03
        };
        final TouchGuiProtocol.DeviceInfo info = TouchGuiProtocol.parseDeviceInfo(packet);
        assertNotNull(info);
        assertEquals(506, info.productId);
        assertEquals(12, info.versionCode);
        assertEquals(1, info.runMode);
        assertEquals(2, info.batteryStatus);
        assertEquals(88, info.batteryEnergy);
        assertTrue(info.paired);
        assertEquals(7, info.platform);
        assertEquals(787, info.protocolVersion);

        packet[8] = 0;
        final TouchGuiProtocol.DeviceInfo unpaired = TouchGuiProtocol.parseDeviceInfo(packet);
        assertNotNull(unpaired);
        assertFalse(unpaired.paired);
    }

    @Test
    public void testParseBatteryInfo() {
        final byte[] packet = new byte[]{
                0x02, 0x05,
                1,
                (byte) 0xE8, 0x0F, // 4072 mV
                2,
                76,
                (byte) 0xEA, 0x07, 12, 25, 10, 30, 0
        };
        final TouchGuiProtocol.BatteryInfo bat = TouchGuiProtocol.parseBatteryInfo(packet);
        assertNotNull(bat);
        assertEquals(1, bat.type);
        assertEquals(4072, bat.voltageRaw);
        assertEquals(2, bat.status);
        assertEquals(76, bat.level);
        assertNotNull(bat.lastCharging);
        assertEquals(2026, bat.lastCharging.get(Calendar.YEAR));
        assertEquals(Calendar.DECEMBER, bat.lastCharging.get(Calendar.MONTH));
        assertEquals(25, bat.lastCharging.get(Calendar.DAY_OF_MONTH));

        assertNull(TouchGuiProtocol.parseBatteryInfo(new byte[]{0x02, 0x01, 0, 0, 0, 0, 0}));
    }

    @Test
    public void testBuildCallNotificationSinglePacket() {
        final List<byte[]> packets = TouchGuiProtocol.buildCallNotification("1234", "Bob", false, true, 244);
        assertEquals(1, packets.size());
        final byte[] expected = new byte[]{
                0x05, 0x01, 0x04, 0x03,
                '1', '2', '3', '4',
                'B', 'o', 'b'
        };
        assertArrayEquals(expected, packets.get(0));
    }

    @Test
    public void testBuildAppNotificationV2FrameAndCrc() {
        final List<byte[]> chunks = TouchGuiProtocol.buildAppNotification(
                "SMS", "Alice", "Hello", 0x01, 0x0313, false, 7, 244);
        assertEquals(1, chunks.size());
        final byte[] chunk = chunks.get(0);
        assertEquals(0x33, chunk[0]);

        final byte[] inner = new byte[chunk.length - 1];
        System.arraycopy(chunk, 1, inner, 0, inner.length);
        final ByteBuffer buf = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals((byte) 0xDA, buf.get());
        assertEquals((byte) 0xAD, buf.get());
        assertEquals((byte) 0xDA, buf.get());
        assertEquals((byte) 0xAD, buf.get());
        assertEquals(0x01, buf.get());
        final int len = buf.getShort() & 0xFFFF;
        assertEquals(inner.length - 2, len);
        assertEquals(0x000B, buf.getShort() & 0xFFFF);
        assertEquals(7, buf.getShort() & 0xFFFF);

        final int expectedCrc = TouchGuiProtocol.crc16CcittFalse(inner, inner.length - 2);
        final int actualCrc = ByteBuffer.wrap(inner, inner.length - 2, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
        assertEquals(expectedCrc, actualCrc);
    }

    @Test
    public void testParseHealthCountsAndStepTotals() {
        final TouchGuiProtocol.HealthCounts counts = TouchGuiProtocol.parseHealthCounts(
                new byte[]{0x08, 0x01, 0, 0, 3, 2, 1, 0});
        assertNotNull(counts);
        assertEquals(3, counts.stepDays);
        assertEquals(2, counts.sleepDays);
        assertEquals(1, counts.heartRateDays);
        assertEquals(0, counts.bpDays);

        final ByteBuffer stepBuf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        stepBuf.put((byte) 0x08).put((byte) 0x03).put((byte) 2).put((byte) 0);
        stepBuf.putInt(5432).putInt(210).putInt(3800).putInt(45);
        final TouchGuiProtocol.StepTotals totals = TouchGuiProtocol.parseStepTotalsPacket(stepBuf.array());
        assertNotNull(totals);
        assertEquals(5432, totals.totalSteps);
        assertEquals(210, totals.totalCalories);
        assertEquals(3800, totals.totalDistance);
        assertEquals(45, totals.totalActiveTime);
        assertArrayEquals(new byte[]{0x02, (byte) 0xF3}, TouchGuiProtocol.getV2HealthCounts());
    }

    @Test
    public void testBuildMusicSyncV2Frame() {
        final List<byte[]> chunks = TouchGuiProtocol.buildMusicSync(true, "Song", 15, 8, 9, 244);
        assertEquals(1, chunks.size());
        final byte[] chunk = chunks.get(0);
        assertEquals(0x33, chunk[0]);
        final byte[] inner = new byte[chunk.length - 1];
        System.arraycopy(chunk, 1, inner, 0, inner.length);

        final ByteBuffer header = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN);
        header.position(5);
        assertEquals(73 + 11, header.getShort() & 0xFFFF);
        assertEquals(0x000A, header.getShort() & 0xFFFF);
        assertEquals(9, header.getShort() & 0xFFFF);

        assertEquals(1, inner[11]); // isPlaying
        assertEquals(0, inner[16]); // big-endian titleLen high byte
        assertEquals(4, inner[17]); // big-endian titleLen low byte
        assertEquals('S', inner[18]);
        assertEquals(15, inner[82]); // maxVolume
        assertEquals(8, inner[83]);  // currentVolume

        final int expectedCrc = TouchGuiProtocol.crc16CcittFalse(inner, inner.length - 2);
        final int actualCrc = ByteBuffer.wrap(inner, inner.length - 2, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
        assertEquals(expectedCrc, actualCrc);
    }

    @Test
    public void testParseLiveStepPacketsFromWatch() {
        // Captured verbatim from FT_A9505_F5F1
        final byte[] headerPkt = new byte[]{
                0x08, 0x03, 0x01, 0x0C,
                (byte) 0xEA, 0x07, 0x0C, 0x19,
                0x00, 0x00, 0x0F, 0x39, 0x15,
                0, 0, 0, 0, 0, 0, 0
        };
        final TouchGuiProtocol.StepHeader header = TouchGuiProtocol.parseStepHeaderPacket(headerPkt);
        assertNotNull(header);
        assertEquals(2026, header.year);
        assertEquals(12, header.month);
        assertEquals(25, header.day);
        assertEquals(0, header.minuteOffset);
        assertEquals(15, header.perMinute);
        assertEquals(57, header.itemCount);
        assertEquals(21, header.packetCount);

        final byte[] totalsPkt = new byte[]{
                0x08, 0x03, 0x02, 0x12,
                0x0B, 0x0A, 0x00, 0x00,
                0x53, 0x00, 0x00, 0x00,
                0x65, 0x07, 0x00, 0x00,
                0x08, 0x00, 0x00, 0x00
        };
        final TouchGuiProtocol.StepTotals totals = TouchGuiProtocol.parseStepTotalsPacket(totalsPkt);
        assertNotNull(totals);
        assertEquals(2571, totals.totalSteps);
        assertEquals(83, totals.totalCalories);
        assertEquals(1893, totals.totalDistance);
        assertEquals(8, totals.totalActiveTime);

        final byte[] dataPkt03 = new byte[]{
                0x08, 0x03, 0x03, 0x0F,
                (byte) 0xE5, (byte) 0xC9, 0x50, 0x20, 0x1D,
                0x04, 0x01, 0x08, 0x00, 0x03,
                (byte) 0xD0, 0x01, 0x0C, 0x60, 0x05,
                0x00
        };
        final List<TouchGuiProtocol.StepSlot> slots = TouchGuiProtocol.parseStepDataPacket(dataPkt03);
        assertEquals(3, slots.size());
        assertEquals(633, slots.get(0).steps);
        assertEquals(3, slots.get(0).activeMinutes);
        assertEquals(20, slots.get(0).calories);
        assertEquals(466, slots.get(0).distanceMeters);
        assertEquals(65, slots.get(1).steps);
        assertEquals(116, slots.get(2).steps);
    }

    @Test
    public void testParseSleepAndHrPackets() {
        final byte[] sleepHeaderPkt = new byte[]{
                0x08, 0x04, 0x01, 0x0C,
                (byte) 0xEA, 0x07, 0x0C, 0x19,
                7, 30, (byte) 0xA4, 0x01, 5, 0
        };
        final TouchGuiProtocol.SleepHeader sh = TouchGuiProtocol.parseSleepHeaderPacket(sleepHeaderPkt);
        assertNotNull(sh);
        assertEquals(2026, sh.year);
        assertEquals(7, sh.endHour);
        assertEquals(30, sh.endMinute);
        assertEquals(420, sh.totalMinutes);
        assertEquals(5, sh.itemCount);

        final List<TouchGuiProtocol.SleepStage> stages = TouchGuiProtocol.parseSleepDataPacket(
                new byte[]{0x08, 0x04, 0x03, 0x04, 0x02, 45, 0x03, 60});
        assertEquals(2, stages.size());
        assertEquals(TouchGuiProtocol.SLEEP_LIGHT, stages.get(0).stage);
        assertEquals(45, stages.get(0).durationMinutes);
        assertEquals(TouchGuiProtocol.SLEEP_DEEP, stages.get(1).stage);
        assertEquals(60, stages.get(1).durationMinutes);

        final List<TouchGuiProtocol.HrEntry> hr = TouchGuiProtocol.parseHrDataPacket(
                new byte[]{0x08, 0x07, 0x03, 0x04, 0x05, 72, 0x05, 0x00});
        assertEquals(2, hr.size());
        assertEquals(5, hr.get(0).deltaMinutes);
        assertEquals(72, hr.get(0).bpm);
        assertEquals(0, hr.get(1).bpm);

        assertArrayEquals(new byte[]{0x08, 0x04, 0x02}, TouchGuiProtocol.ackSleep(false));
        assertArrayEquals(new byte[]{0x08, 0x06, 0x02}, TouchGuiProtocol.ackSleep(true));
        assertArrayEquals(new byte[]{0x08, 0x07, 0x02}, TouchGuiProtocol.ackHeartRate(false));
        assertArrayEquals(new byte[]{0x08, 0x08, 0x02}, TouchGuiProtocol.ackHeartRate(true));
    }

    @Test
    public void testAutoHrConfigAndProfileBuilders() {
        assertArrayEquals(new byte[]{0x02, (byte) 0xB5}, TouchGuiProtocol.getAutoHrConfig());
        assertArrayEquals(new byte[]{0x02, (byte) 0xB1}, TouchGuiProtocol.getUserProfile());

        final byte[] enable = TouchGuiProtocol.setAutoHrConfig(true, 0, 0, 23, 59, 10);
        assertArrayEquals(new byte[]{
                0x03, 0x25, (byte) 0x88, 0x01, 0x00, 0x00, 23, 59, 10
        }, enable);

        final byte[] disable = TouchGuiProtocol.setAutoHrConfig(false, 0, 0, 0, 0, 0);
        assertArrayEquals(new byte[]{
                0x03, 0x25, 0x55, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        }, disable);

        // Live capture from FT_A9505_F5F1 (dv3.java:135 quirk: stopHour=11, stopMinute=59)
        final TouchGuiProtocol.AutoHrConfig live = TouchGuiProtocol.parseAutoHrConfig(
                new byte[]{0x02, (byte) 0xB5, (byte) 0x88, 0x01, 0x00, 0x00, 0x0B, 0x3B, 0x0A});
        assertNotNull(live);
        assertEquals(0x88, live.mode);
        assertTrue(live.hasRange);
        assertEquals(0, live.startHour);
        assertEquals(0, live.startMinute);
        assertEquals(11, live.stopHour);
        assertEquals(59, live.stopMinute);
        assertEquals(10, live.intervalMinutes);

        // 02 B1 user profile read (k.java:268-277) and 03 10 write (cai.java:59-67)
        final TouchGuiProtocol.UserProfile unset = TouchGuiProtocol.parseUserProfile(
                new byte[]{0x02, (byte) 0xB1, 0, 0, 0, 0, 0, 0, 0, 0});
        assertNotNull(unset);
        assertEquals(0, unset.heightCm);
        assertEquals(0, unset.weightKg);
        assertEquals(0, unset.birthYear);

        final byte[] writeProfile = TouchGuiProtocol.setUserProfile(175, 70, true, 1995, 6, 15);
        assertArrayEquals(new byte[]{
                0x03, 0x10,
                (byte) 175,
                70, 0,
                1,
                (byte) 0xCB, 0x07, // 1995 LE
                6, 15
        }, writeProfile);

        final TouchGuiProtocol.UserProfile roundTrip = TouchGuiProtocol.parseUserProfile(new byte[]{
                0x02, (byte) 0xB1,
                (byte) 175,
                70, 0,
                1,
                (byte) 0xCB, 0x07,
                6, 15
        });
        assertNotNull(roundTrip);
        assertEquals(175, roundTrip.heightCm);
        assertEquals(70, roundTrip.weightKg);
        assertEquals(1, roundTrip.gender);
        assertEquals(1995, roundTrip.birthYear);
        assertEquals(6, roundTrip.birthMonth);
        assertEquals(15, roundTrip.birthDay);
    }

    @Test
    public void testRealisticNonZeroSleepFixturesFor0804And0806() {
        final TimeZone tz = TimeZone.getTimeZone("GMT+05:30");
        final int[] sleepCmds = new int[]{0x04, 0x06};

        for (final int cmd : sleepCmds) {
            // snl.java seq=1 header (0x0A = 10 payload bytes):
            // 2026-12-25, wake at 06:30, totalMinutes=420 (7h -> started 2026-12-24 23:30), 6 stage items, 3 pkts
            final byte[] headerPkt = new byte[]{
                    0x08, (byte) cmd, 0x01, 0x0A,
                    (byte) 0xEA, 0x07, 0x0C, 0x19,
                    6, 30,
                    (byte) 0xA4, 0x01, // 420 LE
                    6, 3
            };
            final TouchGuiProtocol.SleepHeader header = TouchGuiProtocol.parseSleepHeaderPacket(headerPkt);
            assertNotNull("cmd=0x" + Integer.toHexString(cmd), header);
            assertEquals(2026, header.year);
            assertEquals(12, header.month);
            assertEquals(25, header.day);
            assertEquals(6, header.endHour);
            assertEquals(30, header.endMinute);
            assertEquals(420, header.totalMinutes);
            assertEquals(6, header.itemCount);

            // snl.java seq=2 summary (pai fields): light=2 (180m), deep=1 (120m), rem=2 (100m), awake=1 (20m), score=84
            final byte[] totalsPkt = new byte[]{
                    0x08, (byte) cmd, 0x02, 0x0B,
                    2, 1, 1,
                    (byte) 0xB4, 0x00, // 180 LE
                    0x78, 0x00,        // 120 LE
                    84,                // sleepScore
                    2,                 // eyeMoveCount (REM)
                    0x64, 0x00         // 100 LE (REM min)
            };
            final TouchGuiProtocol.SleepTotals totals = TouchGuiProtocol.parseSleepTotalsPacket(totalsPkt);
            assertNotNull("cmd=0x" + Integer.toHexString(cmd), totals);
            assertEquals(2, totals.lightCount);
            assertEquals(180, totals.lightMinutes);
            assertEquals(1, totals.deepCount);
            assertEquals(120, totals.deepMinutes);
            assertEquals(1, totals.awakeCount);
            assertEquals(84, totals.sleepScore);
            assertEquals(2, totals.remCount);
            assertEquals(100, totals.remMinutes);

            // snl.java seq=3 stages (stage, durationMin) summing to 420 min
            final byte[] stagePkt = new byte[]{
                    0x08, (byte) cmd, 0x03, 0x0C,
                    TouchGuiProtocol.SLEEP_LIGHT, 90,
                    TouchGuiProtocol.SLEEP_DEEP, 120,
                    TouchGuiProtocol.SLEEP_REM, 50,
                    TouchGuiProtocol.SLEEP_AWAKE, 20,
                    TouchGuiProtocol.SLEEP_REM, 50,
                    TouchGuiProtocol.SLEEP_LIGHT, 90
            };
            final List<TouchGuiProtocol.SleepStage> stages = TouchGuiProtocol.parseSleepDataPacket(stagePkt);
            assertEquals(6, stages.size());

            // Verify overnight Unix timestamps in seconds (2026-12-24 23:30:00+05:30 .. 2026-12-25 06:30:00+05:30)
            final Calendar expectedStart = Calendar.getInstance(tz);
            expectedStart.set(2026, Calendar.DECEMBER, 24, 23, 30, 0);
            expectedStart.set(Calendar.MILLISECOND, 0);
            final long startMs = TouchGuiProtocol.computeSleepStartMillis(header, tz);
            assertEquals(expectedStart.getTimeInMillis(), startMs);

            long cursorSec = (startMs / 60_000L) * 60L;
            int totalDurationMin = 0;
            for (final TouchGuiProtocol.SleepStage st : stages) {
                totalDurationMin += st.durationMinutes;
                cursorSec += st.durationMinutes * 60L;
            }
            assertEquals(420, totalDurationMin);
            final Calendar expectedEnd = Calendar.getInstance(tz);
            expectedEnd.set(2026, Calendar.DECEMBER, 25, 6, 30, 0);
            expectedEnd.set(Calendar.MILLISECOND, 0);
            assertEquals(expectedEnd.getTimeInMillis() / 1000L, cursorSec);
        }
    }

    @Test
    public void testParseLiveHrPacketsFromBtsnoop() {
        // Captured verbatim from FT_A9505_F5F1 via btsnoop_hci.log (2026-12-25 16:59:20)
        final byte[] headerPkt = new byte[]{
                0x08, 0x07, 0x01, 0x0D,
                (byte) 0xEA, 0x07, 0x0C, 0x19,
                0x28, 0x00, 0x3A, 0x49, 0x00, 0x0C,
                0, 0, 0, 0, 0, 0
        };
        final TouchGuiProtocol.HrHeader header = TouchGuiProtocol.parseHrHeaderPacket(headerPkt);
        assertNotNull(header);
        assertEquals(2026, header.year);
        assertEquals(12, header.month);
        assertEquals(25, header.day);
        assertEquals(40, header.minuteOffset);
        assertEquals(58, header.silentHr);
        assertEquals(73, header.itemCount);

        final byte[][] dataPkts = new byte[][]{
                hexToBytes("08 07 03 10 00 51 0A 58 0A 52 0A 50 0A 51 0A 45 0A 4E 0A 59"),
                hexToBytes("08 07 04 10 0A 59 0A 64 0A 43 0A 59 0A 3B 0A 3A 0A 39 0A 39"),
                hexToBytes("08 07 05 10 0A 3A 0A 3C 0A 3D 0A 38 0A 3D 0A 3C 0A 3E 0A 3C"),
                hexToBytes("08 07 06 10 0A 3D 0A 41 14 3B 0A 3C 14 3D 0A 77 0A 72 0A 3A"),
                hexToBytes("08 07 07 10 0A 61 0A 3B 0A 4E 0A 4B 0A 4D 0A 3A 0A 3A 0A 3E"),
                hexToBytes("08 07 08 10 0A 3E 0A 36 0A 4A 0A 49 0A 3D 0A 3A 0A 3D 0A 3B"),
                hexToBytes("08 07 09 10 0A 3A 0A 3A 0A 3A 14 5C 0A 54 0A 49 0A 50 0A 5D"),
                hexToBytes("08 07 0A 10 0A 50 0A 58 0A 53 0A 4E 0A 49 0A 4B B3 48 42 58"),
                hexToBytes("08 07 0B 10 01 58 0A 61 0A 57 0A 59 0A 55 0A 5B 14 59 0A 4F"),
                // Final packet carries payloadLen=0x02 followed by stale buffer bytes
                hexToBytes("08 07 0C 02 0A 5A 0A 61 0A 57 0A 59 0A 55 0A 5B 14 59 0A 4F"),
        };

        final java.util.ArrayList<TouchGuiProtocol.HrEntry> all = new java.util.ArrayList<>();
        for (final byte[] pkt : dataPkts) {
            all.addAll(TouchGuiProtocol.parseHrDataPacket(pkt));
        }
        assertEquals(73, all.size());
        assertEquals(0, all.get(0).deltaMinutes);
        assertEquals(81, all.get(0).bpm);
        assertEquals(0xB3, all.get(62).deltaMinutes); // 14:19
        assertEquals(72, all.get(62).bpm);
        assertEquals(0x42, all.get(63).deltaMinutes); // 15:25
        assertEquals(88, all.get(63).bpm);
        assertEquals(10, all.get(72).deltaMinutes);   // 16:56
        assertEquals(90, all.get(72).bpm);

        final Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("GMT+05:30"));
        cal.set(header.year, header.month - 1, header.day, 0, 0, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.MINUTE, header.minuteOffset);
        for (final TouchGuiProtocol.HrEntry entry : all) {
            cal.add(Calendar.MINUTE, entry.deltaMinutes);
        }
        assertEquals(16, cal.get(Calendar.HOUR_OF_DAY));
        assertEquals(56, cal.get(Calendar.MINUTE));
    }

    private static byte[] hexToBytes(final String hex) {
        final String[] parts = hex.trim().split("\\s+");
        final byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }
}
