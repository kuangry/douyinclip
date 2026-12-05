package com.douyinclip.mobile;

import android.graphics.Color;

/** Offline theme data. Indices intentionally retain the original mobile preference mapping. */
public final class ThemeCatalog {
    private ThemeCatalog() {}

    public static final class Theme {
        public final int index;
        public final String id, name, english, tagline, description;
        public final boolean dark;
        public final int bg, surface, field, text, muted, accent, accentText, line, secondary;
        public final float radius, buttonRadius, coverRadius;
        public final int borderWidth, shadow;
        public final String titleFamily;
        public final int[] swatches;

        private Theme(int index, String id, String name, String english, String tagline,
                      String description, boolean dark, String bg, String surface, String field,
                      String text, String muted, String accent, String accentText, String line,
                      String secondary, float radius, float buttonRadius, float coverRadius,
                      int borderWidth, int shadow, String titleFamily, String... swatches) {
            this.index = index;
            this.id = id;
            this.name = name;
            this.english = english;
            this.tagline = tagline;
            this.description = description;
            this.dark = dark;
            this.bg = color(bg);
            this.surface = color(surface);
            this.field = color(field);
            this.text = color(text);
            this.muted = color(muted);
            this.accent = color(accent);
            this.accentText = color(accentText);
            this.line = color(line);
            this.secondary = color(secondary);
            this.radius = radius;
            this.buttonRadius = buttonRadius;
            this.coverRadius = coverRadius;
            this.borderWidth = borderWidth;
            this.shadow = shadow;
            this.titleFamily = titleFamily;
            this.swatches = new int[swatches.length];
            for (int i = 0; i < swatches.length; i++) this.swatches[i] = color(swatches[i]);
        }
    }

    // PC motifs and copy, with mobile-safe text/field contrast (especially the glass theme).
    private static final Theme[] THEMES = {
        new Theme(0, "aurora", "入夜", "AFTERHOURS", "让声音陪你慢下来",
            "深色夜幕、柔紫极光与一点静谧的青绿光。", true,
            "#0D1015", "#171B22", "#12161D", "#ECEEF1", "#A4AABA", "#BAACF4", "#181521", "#30343D", "#83BCAD",
            14, 10, 14, 1, 2, "sans-serif", "#0D1015", "#BAACF4", "#647C76", "#ECEEF1"),
        new Theme(1, "ink", "山间一盏", "SHAN JIAN", "一盏茶的留白",
            "水墨山峰、宣纸肌理与朱印色，安静而温润。", false,
            "#F5F3EB", "#FBFAF5", "#EFEEE7", "#333C32", "#626A56", "#4B5A40", "#FFFFFF", "#D8D8CC", "#A14D38",
            4, 4, 4, 1, 1, "serif", "#F5F3EB", "#333C32", "#4B5A40", "#A14D38"),
        new Theme(2, "glass", "今天很轻", "DAYLIGHT", "把远方装进玻璃",
            "山景蓝天与通透玻璃层次，轻盈明亮。", false,
            "#8DAAB5", "#DEE8EA", "#C5D6DB", "#112F3B", "#294550", "#D8F0F1", "#274752", "#A9C3CC", "#294550",
            18, 18, 18, 1, 2, "sans-serif", "#8DAAB5", "#D8F0F1", "#F8FCFC", "#7396A9"),
        new Theme(3, "notes", "小纸条", "PAPER DAY", "把灵感贴在这里",
            "低饱和便签拼贴，带一点纸张阴影和手账感。", false,
            "#F8F7F2", "#FCFBF7", "#F2F0E9", "#38382F", "#696954", "#626E43", "#FFFFFF", "#DEDDCF", "#88634F",
            10, 8, 4, 1, 2, "sans-serif", "#F8F7F2", "#D9DFBC", "#E8D3C8", "#D9D8EA"),
        new Theme(4, "swiss", "格序", "GRID", "让秩序容纳创意",
            "瑞士网格、理性留白与蓝红几何强调。", false,
            "#F3F1E8", "#FAF9F4", "#F0EEE5", "#20211E", "#696A62", "#2346E8", "#FFFFFF", "#C9C8BF", "#C83920",
            0, 0, 0, 1, 0, "sans-serif-condensed", "#F3F1E8", "#20211E", "#2346E8", "#F24B2C"),
        new Theme(5, "brutal", "不按常理", "OFFSCRIPT", "大胆一点，越界一点",
            "酸黄撞色、粗黑边框与直接醒目的硬阴影。", false,
            "#FFF9ED", "#FFFEF9", "#F5F0E5", "#171717", "#686258", "#E7FC70", "#171717", "#171717", "#665180",
            2, 2, 2, 2, 4, "sans-serif", "#FFF9ED", "#171717", "#E7FC70", "#D5C7F5"),
        new Theme(6, "botanical", "植觉", "HER", "让绿色温柔日常",
            "植物绿、奶油纸色与有机的叶片拱形。", false,
            "#F5F2E8", "#FBF9F1", "#F0EEE3", "#294635", "#5E6B55", "#294635", "#F5F2E8", "#D6D9CA", "#526653",
            18, 2, 18, 1, 1, "serif", "#F5F2E8", "#294635", "#859077", "#D6D9CA"),
        new Theme(7, "pixel", "支线", "SIDEQUEST", "日常也能玩成冒险",
            "复古像素岛、点阵与游戏面板的轻快紫调。", false,
            "#F6F3EC", "#FBF9F2", "#F0EDF4", "#40344F", "#6F6180", "#765E9E", "#FFFFFF", "#D9D2DD", "#655675",
            0, 0, 0, 2, 3, "monospace", "#F6F3EC", "#40344F", "#8B75B1", "#D1C3E0"),
        new Theme(8, "architecture", "之间", "STILL", "在光线与空白之间",
            "建筑极简、暖灰纸色与克制的构线网格。", false,
            "#F1EFEA", "#FAF9F6", "#F0EEE9", "#282923", "#62645A", "#626A56", "#FFFFFF", "#D7D5CE", "#55564F",
            0, 0, 0, 1, 0, "serif", "#F1EFEA", "#282923", "#939588", "#777E6B"),
        new Theme(9, "chrome", "轨道", "ORBIT", "未来触手可及",
            "银色金属带、工业标记与轨道圆环。", false,
            "#E7E8EA", "#F5F6F7", "#E3E5E7", "#202329", "#596169", "#4F6375", "#FFFFFF", "#C7CBD0", "#4C535A",
            16, 16, 16, 1, 2, "sans-serif", "#F7F9FA", "#B8C0C8", "#59626B", "#202329")
    };

    public static int size() { return THEMES.length; }

    public static Theme get(int index) {
        return THEMES[index >= 0 && index < THEMES.length ? index : 0];
    }

    public static Theme byId(String id) {
        if (id != null) for (Theme theme : THEMES) if (theme.id.equals(id)) return theme;
        return THEMES[0];
    }

    /** A fresh array prevents UI sorting from changing the shared catalog order. */
    public static int[] displayOrder() { return new int[] {1, 2, 3, 4, 5, 0, 6, 7, 8, 9}; }

    private static int color(String value) { return Color.parseColor(value); }
}
