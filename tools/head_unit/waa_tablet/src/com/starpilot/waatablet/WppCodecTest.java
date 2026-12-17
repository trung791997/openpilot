package com.starpilot.waatablet;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

public final class WppCodecTest {
  public static void main(String[] args) throws Exception {
    testGoldenWifiStartRequest();
    testWifiInfoResponseRoundTrip();
    testNegativeStatusDecode();
    testSplitFrameRead();
    System.out.println("WppCodecTest: ALL PASSED");
  }

  private static void testGoldenWifiStartRequest() {
    byte[] frame = WppCodec.encodeWifiStartRequestFrame("192.168.77.1", 5288);
    String actual = toHex(frame);
    String expected = "001100010a0c3139322e3136382e37372e3110a829";
    assertEquals(expected, actual, "golden WifiStartRequest frame hex");
  }

  private static void testWifiInfoResponseRoundTrip() throws IOException {
    byte[] frameBytes =
        WppCodec.encodeWifiInfoResponseFrame(
            "StarPilot-AP", "secret-psk-123", "02:00:00:11:22:33");
    WppCodec.Frame frame = WppCodec.readFrame(new ByteArrayInputStream(frameBytes));
    assertTrue(frame != null, "frame must not be null");
    assertEquals(WppCodec.MSG_WIFI_INFO_RESPONSE, frame.msgId, "msgId");
    WppCodec.WifiInfoResponse decoded = WppCodec.decodeWifiInfoResponse(frame.payload);
    assertEquals("StarPilot-AP", decoded.ssid, "ssid");
    assertEquals("secret-psk-123", decoded.key, "key");
    assertEquals("02:00:00:11:22:33", decoded.bssid, "bssid");
    assertEquals(8, decoded.securityMode, "securityMode");
    assertEquals(0, decoded.accessPointType, "accessPointType");
  }

  private static void testNegativeStatusDecode() throws IOException {
    // WifiStartResponse { 1: "192.168.77.1", 2: 5288, 3: -1 (10-byte two's-complement varint) }
    byte[] startRespPayload =
        hexToBytes("0a0c3139322e3136382e37372e3110a82918ffffffffffffffffff01");
    WppCodec.WifiStartResponse sr = WppCodec.decodeWifiStartResponse(startRespPayload);
    assertEquals("192.168.77.1", sr.ip, "WifiStartResponse.ip");
    assertEquals(5288, sr.port, "WifiStartResponse.port");
    assertEquals(-1, sr.status, "WifiStartResponse.status(-1)");

    // WifiConnectStatus { 1: -1 (10-byte varint) }
    byte[] connStatusNeg1 = hexToBytes("08ffffffffffffffffff01");
    assertEquals(-1, WppCodec.decodeWifiConnectStatus(connStatusNeg1).status, "status(-1)");

    // WifiConnectStatus { 1: -2 (10-byte varint) }
    byte[] connStatusNeg2 = hexToBytes("08feffffffffffffffff01");
    assertEquals(-2, WppCodec.decodeWifiConnectStatus(connStatusNeg2).status, "status(-2)");

    // WifiConnectStatus { 1: 0 }
    byte[] connStatusZero = hexToBytes("0800");
    assertEquals(0, WppCodec.decodeWifiConnectStatus(connStatusZero).status, "status(0)");
  }

  private static void testSplitFrameRead() throws IOException {
    byte[] frame1 = WppCodec.encodeWifiStartRequestFrame("192.168.77.1", 5288);
    byte[] frame2 = WppCodec.encodeFrame(WppCodec.MSG_WIFI_INFO_REQUEST, new byte[0]);
    byte[] combined = new byte[frame1.length + frame2.length];
    System.arraycopy(frame1, 0, combined, 0, frame1.length);
    System.arraycopy(frame2, 0, combined, frame1.length, frame2.length);

    // Split frame1 across two reads (3 bytes in header, remainder in second read), then frame2.
    InputStream twoReadStream = new ChunkedInputStream(combined, 3);
    WppCodec.Frame f1 = WppCodec.readFrame(twoReadStream);
    assertTrue(f1 != null, "f1 non-null");
    assertEquals(WppCodec.MSG_WIFI_START_REQUEST, f1.msgId, "f1.msgId");
    assertEquals(
        "0a0c3139322e3136382e37372e3110a829", toHex(f1.payload), "f1.payload");

    WppCodec.Frame f2 = WppCodec.readFrame(twoReadStream);
    assertTrue(f2 != null, "f2 non-null");
    assertEquals(WppCodec.MSG_WIFI_INFO_REQUEST, f2.msgId, "f2.msgId");
    assertEquals(0, f2.payload.length, "f2.payload.length");
    assertTrue(WppCodec.readFrame(twoReadStream) == null, "clean EOF returns null");

    // 1-byte-at-a-time partial reads.
    InputStream oneByteStream = new ChunkedInputStream(frame1, 1);
    WppCodec.Frame fSingle = WppCodec.readFrame(oneByteStream);
    assertTrue(fSingle != null, "fSingle non-null");
    assertEquals(WppCodec.MSG_WIFI_START_REQUEST, fSingle.msgId, "fSingle.msgId");
    assertTrue(Arrays.equals(f1.payload, fSingle.payload), "1-byte read payload match");
    assertTrue(WppCodec.readFrame(oneByteStream) == null, "clean EOF after 1-byte read");
  }

  private static final class ChunkedInputStream extends InputStream {
    private final byte[] data;
    private final int firstChunkLimit;
    private int pos;
    private boolean usedFirst;

    ChunkedInputStream(byte[] data, int firstChunkLimit) {
      this.data = data;
      this.firstChunkLimit = firstChunkLimit;
    }

    @Override
    public int read() {
      if (pos >= data.length) return -1;
      return data[pos++] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (pos >= data.length) return -1;
      int cap = !usedFirst ? firstChunkLimit : (firstChunkLimit == 1 ? 1 : len);
      usedFirst = true;
      int n = Math.min(Math.min(len, cap), data.length - pos);
      System.arraycopy(data, pos, b, off, n);
      pos += n;
      return n;
    }
  }

  private static void assertTrue(boolean cond, String label) {
    if (!cond) {
      System.err.println("FAIL: " + label);
      System.exit(1);
    }
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      System.err.println("FAIL: " + label + " expected=" + expected + " actual=" + actual);
      System.exit(1);
    }
  }

  private static void assertEquals(String expected, String actual, String label) {
    if (!expected.equals(actual)) {
      System.err.println("FAIL: " + label + " expected=" + expected + " actual=" + actual);
      System.exit(1);
    }
  }

  private static String toHex(byte[] data) {
    StringBuilder sb = new StringBuilder(data.length * 2);
    for (byte b : data) {
      sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
      sb.append(Character.forDigit(b & 0xf, 16));
    }
    return sb.toString();
  }

  private static byte[] hexToBytes(String hex) {
    int n = hex.length();
    byte[] out = new byte[n / 2];
    for (int i = 0; i < out.length; i++) {
      int hi = Character.digit(hex.charAt(i * 2), 16);
      int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }
}
