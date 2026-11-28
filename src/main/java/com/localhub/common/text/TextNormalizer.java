package com.localhub.common.text;

/**
 * 通用文本规范化方法
 */
public final class TextNormalizer {

    private TextNormalizer() {
    }

    /**
     * 去除文本首尾空格，并把 {@code null} 或空白文本转换为 {@code null}
     *
     * @param value 原始文本
     * @return 规范化文本，输入为空时返回 {@code null}
     */
    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
