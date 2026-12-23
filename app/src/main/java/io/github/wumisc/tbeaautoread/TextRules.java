package io.github.wumisc.tbeaautoread;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 纯文本规则：不依赖 Android 框架，便于用 JVM 单元测试覆盖。
 */
public final class TextRules {
    private static final Set<String> UI_NOISE = new HashSet<>(Arrays.asList(
            "我的未读", "搜索关键字", "搜索", "新闻", "返回", "更多",
            "新闻资讯", "集团公司新闻资讯", "开讲了", "廉洁风控直通车",
            "要闻", "暂无资讯", "已经到底部，没有更多内容了", "载入中...",
            "文章加载中", "文章加载失败", "文章地址无效", "登录后查看文章",
            "请输入评论", "评论", "发送", "点赞", "取消点赞", "已经到底了",
            "消息通知", "组织架构", "应用中心", "协同文档", "更多", "日程", "待办"
    ));

    private TextRules() {}

    public static String norm(String s) {
        if (s == null) return "";
        return s.replace('\u00A0', ' ').replace('\u3000', ' ')
                .replaceAll("[\\t\\r]+", " ")
                .replaceAll(" {2,}", " ")
                .trim();
    }

    public static String normalizeTitleForCompare(String title) {
        String t = norm(title).toLowerCase(Locale.ROOT);
        return t.replaceAll("[\\s，。！？、,.!?：:；“”\"'（）()《》<>【】\\[\\]|·—\\-]+", "");
    }

    public static boolean isNoise(String raw) {
        String s = norm(raw);
        if (s.isEmpty()) return true;
        if (UI_NOISE.contains(s)) return true;
        if (s.matches("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}.*$")) return true;
        if (s.matches("^(新闻资讯|集团公司新闻资讯|开讲了|廉洁风控直通车)\\s+\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}.*$")) {
            return true;
        }
        if (s.matches("^\\d+$")) return true;
        if (s.startsWith("阅读量")) return true;
        if (s.contains("已经到底部") || s.contains("没有更多内容")) return true;
        return false;
    }

    /**
     * 把无障碍节点里合并的 “标题 + 来源 + 日期” 文本拆出标题。
     */
    public static String extractTitle(String raw) {
        if (raw == null) return "";
        String[] lines = raw.replace('\u00A0', ' ').replace('\u3000', ' ')
                .split("[\\r\\n]+");
        for (String line : lines) {
            String t = norm(line);
            if (!t.isEmpty()) return stripTrailingMeta(t);
        }
        return "";
    }

    private static String stripTrailingMeta(String t) {
        // 常见形式：标题 新闻资讯 2026-12-22 / 标题 集团公司新闻资讯 2026-12-22
        String s = t;
        String[] markers = {" 新闻资讯 ", " 集团公司新闻资讯 ", " 开讲了 ", " 廉洁风控直通车 "};
        for (String marker : markers) {
            int idx = s.indexOf(marker);
            if (idx >= 4) {
                s = s.substring(0, idx).trim();
            }
        }
        // 标题后直接跟日期
        int dateIdx = indexOfDate(s);
        if (dateIdx >= 4) {
            s = s.substring(0, dateIdx).trim();
        }
        return s;
    }

    private static int indexOfDate(String s) {
        for (int i = 4; i < s.length() - 9; i++) {
            char c = s.charAt(i);
            if (c != '2') continue;
            if (s.charAt(i + 1) != '0') continue;
            // 前面必须是空白或常见分隔符，避免把标题里的数字切开
            char prev = s.charAt(i - 1);
            if (!(Character.isWhitespace(prev) || prev == '｜' || prev == '|' || prev == '·')) continue;
            boolean ok = Character.isDigit(s.charAt(i + 2)) && Character.isDigit(s.charAt(i + 3))
                    && (s.charAt(i + 4) == '-' || s.charAt(i + 4) == '/' || s.charAt(i + 4) == '.')
                    && Character.isDigit(s.charAt(i + 5)) && Character.isDigit(s.charAt(i + 6))
                    && (s.charAt(i + 7) == '-' || s.charAt(i + 7) == '/' || s.charAt(i + 7) == '.')
                    && Character.isDigit(s.charAt(i + 8));
            if (ok) return i;
        }
        return -1;
    }

    public static boolean looksLikeTitle(String title) {
        String t = norm(title);
        if (t.length() < 4 || t.length() > 120) return false;
        if (isNoise(t)) return false;
        int cjkOrLetter = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetter(c)) cjkOrLetter++;
        }
        return cjkOrLetter >= 4;
    }

    /**
     * 从「我的未读」列表中挑选首个未处理标题。用于单元测试与节点筛选共享。
     */
    public static String pickFirstUnreadTitle(List<String> rawNodeTexts, Set<String> processedNormalized) {
        for (String raw : rawNodeTexts) {
            String title = extractTitle(raw);
            if (!looksLikeTitle(title)) continue;
            String key = normalizeTitleForCompare(title);
            if (processedNormalized != null && processedNormalized.contains(key)) continue;
            return title;
        }
        return null;
    }

    public static List<String> lines(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String line : raw.split("[\\r\\n]+")) {
            String t = norm(line);
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }
}