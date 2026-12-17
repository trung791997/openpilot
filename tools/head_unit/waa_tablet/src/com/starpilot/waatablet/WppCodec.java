package com.starpilot.waatablet;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

// Pure-Java Wi-Fi Projection Protocol (WPP) framing and protobuf codec.
// Framing: [uint16 BE payload_len][uint16 BE msg_id][protobuf payload]
// payload_len excludes the 4-byte header.
public final class WppCodec {
  public static final int MSG_WIFI_START_REQUEST = 1;
  public static final int MSG_WIFI_INFO_REQUEST = 2;
  public static final int MSG_WIFI_INFO_RESPONSE = 3;
  public static final int MSG_WIFI_CONNECT_STATUS = 6;
  public static final int MSG_WIFI_START_RESPONSE = 7;

  public static final int DEFAULT_SECURITY_MODE = 8; // WPA2_PERSONAL
  public static final int DEFAULT_ACCESS_POINT_TYPE = 0; // STATIC

  private static final int WIRE_VARINT = 0;
  private static final int WIRE_FIXED64 = 1;
  private static final int WIRE_LEN = 2;
  private static final int WIRE_FIXED32 = 5;

  private static final Charset UTF8 = Charset.forName("UTF-8");

  public static final class Frame {
    public final int msgId;
    public final byte[] payload;

    public Frame(int msgId, byte[] payload) {
      this.msgId = msgId;
      this.payload = payload;
    }
  }

  public static final class WifiInfoResponse {
    public final String ssid;
    public final String key;
    public final String bssid;
    public final int securityMode;
    public final int accessPointType;

    public WifiInfoResponse(
        String ssid, String key, String bssid, int securityMode, int accessPointType) {
      this.ssid = ssid;
      this.key = key;
      this.bssid = bssid;
      this.securityMode = securityMode;
      this.accessPointType = accessPointType;
    }
  }

  public static final class WifiStartResponse {
    public final String ip;
    public final int port;
    public final int status;

    public WifiStartResponse(String ip, int port, int status) {
      this.ip = ip;
      this.port = port;
      this.status = status;
    }
  }

  public static final class WifiConnectStatus {
    public final int status;

    public WifiConnectStatus(int status) {
      this.status = status;
    }
  }

  public static byte[] encodeFrame(int msgId, byte[] payload) {
    int len = payload == null ? 0 : payload.length;
    if (len > 65535) throw new IllegalArgumentException("payload too large: " + len);
    if (msgId < 0 || msgId > 65535) throw new IllegalArgumentException("invalid msgId: " + msgId);
    byte[] out = new byte[4 + len];
    out[0] = (byte) ((len >>> 8) & 0xff);
    out[1] = (byte) (len & 0xff);
    out[2] = (byte) ((msgId >>> 8) & 0xff);
    out[3] = (byte) (msgId & 0xff);
    if (len > 0) System.arraycopy(payload, 0, out, 4, len);
    return out;
  }

  // Returns null on clean EOF before the first header byte; throws EOFException on truncated frame.
  public static Frame readFrame(InputStream in) throws IOException {
    int b0 = in.read();
    if (b0 < 0) return null;
    byte[] hdr = new byte[4];
    hdr[0] = (byte) b0;
    readFully(in, hdr, 1, 3);
    int len = ((hdr[0] & 0xff) << 8) | (hdr[1] & 0xff);
    int msgId = ((hdr[2] & 0xff) << 8) | (hdr[3] & 0xff);
    byte[] payload = new byte[len];
    if (len > 0) readFully(in, payload, 0, len);
    return new Frame(msgId, payload);
  }

  private static void readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
    int pos = 0;
    while (pos < len) {
      int n = in.read(dst, off + pos, len - pos);
      if (n < 0) throw new EOFException("truncated WPP frame (" + pos + "/" + len + ")");
      pos += n;
    }
  }

  public static byte[] encodeWifiStartRequest(String ip, int port) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (ip != null) writeStringField(out, 1, ip);
    writeInt32Field(out, 2, port);
    return out.toByteArray();
  }

  public static byte[] encodeWifiStartRequestFrame(String ip, int port) {
    return encodeFrame(MSG_WIFI_START_REQUEST, encodeWifiStartRequest(ip, port));
  }

  public static byte[] encodeWifiInfoResponse(String ssid, String key, String bssid) {
    return encodeWifiInfoResponse(
        ssid, key, bssid, DEFAULT_SECURITY_MODE, DEFAULT_ACCESS_POINT_TYPE);
  }

  public static byte[] encodeWifiInfoResponse(
      String ssid, String key, String bssid, int securityMode, int accessPointType) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (ssid != null) writeStringField(out, 1, ssid);
    if (key != null) writeStringField(out, 2, key);
    if (bssid != null) writeStringField(out, 3, bssid);
    writeInt32Field(out, 4, securityMode);
    writeInt32Field(out, 5, accessPointType);
    return out.toByteArray();
  }

  public static byte[] encodeWifiInfoResponseFrame(String ssid, String key, String bssid) {
    return encodeFrame(MSG_WIFI_INFO_RESPONSE, encodeWifiInfoResponse(ssid, key, bssid));
  }

  public static byte[] encodeWifiInfoResponseFrame(
      String ssid, String key, String bssid, int securityMode, int accessPointType) {
    return encodeFrame(
        MSG_WIFI_INFO_RESPONSE,
        encodeWifiInfoResponse(ssid, key, bssid, securityMode, accessPointType));
  }

  public static WifiInfoResponse decodeWifiInfoResponse(byte[] payload) throws IOException {
    String ssid = "";
    String key = "";
    String bssid = "";
    int securityMode = 0;
    int accessPointType = 0;
    Reader r = new Reader(payload);
    while (!r.eof()) {
      int tag = r.readTag();
      int field = tag >>> 3;
      int wire = tag & 7;
      if (field == 1 && wire == WIRE_LEN) {
        ssid = r.readString();
      } else if (field == 2 && wire == WIRE_LEN) {
        key = r.readString();
      } else if (field == 3 && wire == WIRE_LEN) {
        bssid = r.readString();
      } else if (field == 4 && wire == WIRE_VARINT) {
        securityMode = (int) r.readVarint64();
      } else if (field == 5 && wire == WIRE_VARINT) {
        accessPointType = (int) r.readVarint64();
      } else {
        r.skipField(wire);
      }
    }
    return new WifiInfoResponse(ssid, key, bssid, securityMode, accessPointType);
  }

  public static WifiStartResponse decodeWifiStartResponse(byte[] payload) throws IOException {
    String ip = "";
    int port = 0;
    int status = 0;
    Reader r = new Reader(payload);
    while (!r.eof()) {
      int tag = r.readTag();
      int field = tag >>> 3;
      int wire = tag & 7;
      if (field == 1 && wire == WIRE_LEN) {
        ip = r.readString();
      } else if (field == 2 && wire == WIRE_VARINT) {
        port = (int) r.readVarint64();
      } else if (field == 3 && wire == WIRE_VARINT) {
        status = (int) r.readVarint64();
      } else {
        r.skipField(wire);
      }
    }
    return new WifiStartResponse(ip, port, status);
  }

  public static WifiConnectStatus decodeWifiConnectStatus(byte[] payload) throws IOException {
    int status = 0;
    Reader r = new Reader(payload);
    while (!r.eof()) {
      int tag = r.readTag();
      int field = tag >>> 3;
      int wire = tag & 7;
      if (field == 1 && wire == WIRE_VARINT) {
        status = (int) r.readVarint64();
      } else {
        r.skipField(wire);
      }
    }
    return new WifiConnectStatus(status);
  }

  private static void writeTag(ByteArrayOutputStream out, int field, int wireType) {
    writeVarint64(out, ((long) field << 3) | (wireType & 7));
  }

  private static void writeStringField(ByteArrayOutputStream out, int field, String value) {
    byte[] utf8 = value.getBytes(UTF8);
    writeTag(out, field, WIRE_LEN);
    writeVarint64(out, utf8.length);
    out.write(utf8, 0, utf8.length);
  }

  // Standard protobuf int32 (non-zigzag): negative values sign-extend to 64 bits (10-byte varint).
  private static void writeInt32Field(ByteArrayOutputStream out, int field, int value) {
    writeTag(out, field, WIRE_VARINT);
    writeVarint64(out, (long) value);
  }

  private static void writeVarint64(ByteArrayOutputStream out, long value) {
    long v = value;
    while ((v & ~0x7fL) != 0L) {
      out.write((int) ((v & 0x7fL) | 0x80L));
      v >>>= 7;
    }
    out.write((int) v);
  }

  private static final class Reader {
    private final byte[] buf;
    private int pos;

    Reader(byte[] buf) {
      this.buf = buf == null ? new byte[0] : buf;
    }

    boolean eof() {
      return pos >= buf.length;
    }

    int readTag() throws IOException {
      int tag = (int) readVarint64();
      if ((tag >>> 3) == 0) throw new IOException("invalid protobuf tag 0");
      return tag;
    }

    long readVarint64() throws IOException {
      long result = 0L;
      for (int shift = 0; shift < 64; shift += 7) {
        if (pos >= buf.length) throw new EOFException("truncated varint");
        byte b = buf[pos++];
        result |= (long) (b & 0x7f) << shift;
        if ((b & 0x80) == 0) return result;
      }
      throw new IOException("malformed varint (>10 bytes)");
    }

    String readString() throws IOException {
      long rawLen = readVarint64();
      if (rawLen < 0 || rawLen > buf.length - pos) {
        throw new EOFException("invalid length-delimited field: " + rawLen);
      }
      int len = (int) rawLen;
      String s = new String(buf, pos, len, UTF8);
      pos += len;
      return s;
    }

    void skipField(int wireType) throws IOException {
      if (wireType == WIRE_VARINT) {
        readVarint64();
      } else if (wireType == WIRE_FIXED64) {
        skipBytes(8);
      } else if (wireType == WIRE_LEN) {
        long rawLen = readVarint64();
        if (rawLen < 0 || rawLen > buf.length - pos) {
          throw new EOFException("invalid skip length: " + rawLen);
        }
        pos += (int) rawLen;
      } else if (wireType == WIRE_FIXED32) {
        skipBytes(4);
      } else {
        throw new IOException("unsupported wire type: " + wireType);
      }
    }

    private void skipBytes(int count) throws IOException {
      if (count > buf.length - pos) throw new EOFException("truncated fixed field");
      pos += count;
    }
  }

  private WppCodec() {}
}
