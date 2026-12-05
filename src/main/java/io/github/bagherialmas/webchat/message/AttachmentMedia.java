package io.github.bagherialmas.webchat.message;

import java.nio.charset.StandardCharsets;

record AttachmentMedia(String kind, String type) {
    static AttachmentMedia detect(byte[] bytes) {
        String prefix = new String(bytes, StandardCharsets.ISO_8859_1);
        if (prefix.startsWith("\u00ff\u00d8\u00ff")) return new AttachmentMedia("IMAGE", "image/jpeg");
        if (prefix.startsWith("\u0089PNG\r\n\u001a\n")) return new AttachmentMedia("IMAGE", "image/png");
        if (prefix.startsWith("GIF87a") || prefix.startsWith("GIF89a")) return new AttachmentMedia("IMAGE", "image/gif");
        if (prefix.startsWith("RIFF") && prefix.startsWith("WEBP", 8)) return new AttachmentMedia("IMAGE", "image/webp");
        if (prefix.startsWith("RIFF") && prefix.startsWith("WAVE", 8)) return new AttachmentMedia("VOICE", "audio/wav");
        if (prefix.startsWith("OggS") && (prefix.contains("OpusHead") || prefix.contains("vorbis"))) {
            return new AttachmentMedia("VOICE", "audio/ogg");
        }
        if (prefix.startsWith("ID3") || (bytes.length > 3 && (bytes[0] & 255) == 255
                && (bytes[1] & 0xE0) == 0xE0 && (bytes[1] & 6) != 0)) {
            return new AttachmentMedia("VOICE", "audio/mpeg");
        }
        if (prefix.startsWith("ftyp", 4)) {
            if (prefix.startsWith("M4A ", 8) || prefix.startsWith("M4B ", 8)
                    || (handler(prefix, "soun") && !handler(prefix, "vide"))) {
                return new AttachmentMedia("VOICE", "audio/mp4");
            }
            if (prefix.startsWith("isom", 8) || prefix.startsWith("mp4", 8) || prefix.startsWith("iso", 8)
                    || prefix.startsWith("avc1", 8) || prefix.startsWith("M4V ", 8)) {
                return new AttachmentMedia("VIDEO", "video/mp4");
            }
        }
        if (prefix.startsWith("\u001a\u0045\u00df\u00a3") && prefix.indexOf("webm") >= 0
                && prefix.indexOf("webm") < 64) {
            if (prefix.contains("V_VP8") || prefix.contains("V_VP9") || prefix.contains("V_AV1")) {
                return new AttachmentMedia("VIDEO", "video/webm");
            }
            if (prefix.contains("A_OPUS") || prefix.contains("A_VORBIS")) return new AttachmentMedia("VOICE", "audio/webm");
        }
        return new AttachmentMedia("FILE", "application/octet-stream");
    }
    private static boolean handler(String prefix, String type) {
        for (int index = prefix.indexOf("hdlr"); index >= 0; index = prefix.indexOf("hdlr", index + 4)) {
            if (prefix.startsWith(type, index + 12)) return true;
        }
        return false;
    }
}
