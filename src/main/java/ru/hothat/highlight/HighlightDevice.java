package ru.hothat.highlight;

import java.util.regex.Pattern;

/** Compatibility for old installed builds. Current clients also opt out explicitly. */
final class HighlightDevice {
    private static final Pattern MOBILE = Pattern.compile(
            "Android|iPhone|iPad|iPod|Windows Phone|IEMobile|Mobile/|Silk/|webOS|Opera Mini",
            Pattern.CASE_INSENSITIVE);
    private HighlightDevice() {}
    static boolean mobile(String agent, String hint) {
        return "?1".equals(hint) || agent != null && MOBILE.matcher(agent).find();
    }
}
