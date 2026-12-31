package ch.plum.re2recomp;

import java.util.Locale;

enum PadHints {
    TOUCH("", "", "", "L", "R"),
    STANDARD("Start", "B", "A", "LB", "RB"),
    PLAYSTATION("Options", "○", "×", "L1", "R1");

    final String[] buttons;
    final String left, right;

    PadHints(String start, String back, String select, String left, String right) {
        buttons = new String[]{start, back, select};
        this.left = left;
        this.right = right;
    }

    static PadHints identify(int vendor, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return vendor == 0x054c || n.contains("dualsense") || n.contains("dualshock")
                || n.contains("playstation") || n.contains("dual shock")
                ? PLAYSTATION : STANDARD;
    }
}
