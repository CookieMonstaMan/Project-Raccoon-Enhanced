package ch.plum.re2recomp;

/* Small declarative model of the launcher screens drawn by LauncherView. */
final class UiModel {
    static final int SCREEN_HOME = 0;
    static final int SCREEN_GRAPHICS = 1;
    static final int SCREEN_CONTROLS = 2;
    static final int SCREEN_GAMEDATA = 3;
    static final int SCREEN_TOOLS = 4;
    static final int SCREEN_ABOUT = 5;

    static final int ICON_NONE = -1;
    static final int ICON_PLAY = 0;
    static final int ICON_GRAPHICS = 1;
    static final int ICON_CONTROLS = 2;
    static final int ICON_DATA = 3;
    static final int ICON_TOOLS = 4;
    static final int ICON_INFO = 5;
    static final int ICON_PICTURE = 6;
    static final int ICON_DRIVER = 7;
    static final int ICON_LINK = 8;

    static final int ICON_BACK = 9, ICON_CHECK = 10, ICON_DELETE = 11,
            ICON_COPY = 12, ICON_EXPORT = 13, ICON_ADJUST = 14;
    boolean canStart;

    static final class Row {
        final String id;
        String title = "";
        String sub = "";
        String value = "";       // right-hand text: current value (with arrows) or action meta
        boolean adjustable;      // changed with left/right
        boolean action;          // activates on Enter / tap
        boolean disabled;
        int icon = ICON_NONE;
        int options;             // number of option pips for adjustable rows
        int optionIndex;
        Row(String id) { this.id = id; }
    }

    static final class Detail {
        String title = "";
        String body = "";
        String note = "";
        final java.util.List<String[]> pairs = new java.util.ArrayList<>();
        Detail(String title, String body) { this.title = title; this.body = body; }
    }

    static final class Preset {
        String id = "", title = "", l1 = "", l2 = "";
        boolean inUse, recommended;
    }

    int screen = SCREEN_HOME;
    int tab = 0;
    String title = "";
    String chip = "";
    String listHeader = "";
    String status = "";
    final java.util.List<Row> rows = new java.util.ArrayList<>();
    final java.util.Map<String, Detail> details = new java.util.LinkedHashMap<>();
    final java.util.List<Preset> presets = new java.util.ArrayList<>();
    final java.util.List<String> tabs = new java.util.ArrayList<>();
    final java.util.List<String> pills = new java.util.ArrayList<>();
    String homeNote = "";
    String storageTitle = "";
    String storageText = "";
    float storageFrac = -1f;
    String aboutTitle = "";
    String aboutIntro = "";
    String aboutFoot = "";
    final java.util.List<String[]> aboutPairs = new java.util.ArrayList<>();
}
