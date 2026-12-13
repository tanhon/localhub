package com.localhub.ruledocument.domain;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.ruledocument.domain.RuleState.Entry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

public final class RuleHashes {
    private RuleHashes() {}

    public static String normalize(String text) {
        String lines = text.replace("\r\n", "\n").replace('\r', '\n');
        int start = 0, end = lines.length();
        while (start < end && whitespace(lines.charAt(start))) start++;
        while (end > start && whitespace(lines.charAt(end - 1))) end--;
        return lines.substring(start, end);
    }

    // Python str.strip 还识别 NEL、NBSP、窄不换行空格等分隔符。
    private static boolean whitespace(char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch) || ch == '\u0085';
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String snapshot(String profile, List<Entry> entries) {
        if (entries.isEmpty()) throw new BusinessException(ErrorCode.CONFLICT, "至少保留一篇生效文档");
        if (entries.size() > 32 || entries.stream().mapToInt(Entry::byteCount).sum() > 1048576
                || entries.stream().mapToInt(Entry::chunkCount).sum() > 512) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE, "快照不能超过 32 篇、1 MiB 或 512 块");
        }
        StringBuilder lines = new StringBuilder("profile:").append(profile);
        entries.stream().sorted(Comparator.comparing(Entry::docId)).forEach(e -> lines.append('\n')
                .append(e.docId()).append('|').append(e.versionNo()).append('|').append(e.contentSha256()));
        return sha256(lines.toString());
    }

    public static String etag(long revision, String hash) {
        return "\"rev-" + revision + "-" + hash + "\"";
    }
}
