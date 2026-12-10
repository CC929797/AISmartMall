package com.easymall.component.shopping;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析需要在同一个 SKU 属性值中完整匹配的长宽尺寸。
 * 用户说「120×190cm」，目录可以写成「1200mm*1900mm」或「1.2m×1.9m」。两边分别换算后数值相等才算命中。
 * 生成的规则由 MySQL 初筛和 Java 复核共用，两个数值按原顺序组成一组。
 */
final class SkuDimensions {
    private static final String NUMBER = "([0-9]{1,7}(?:\\.[0-9]{1,3})?)";
    private static final String UNIT = "(mm|cm|m|毫米|厘米|米)";
    private static final String SEPARATOR = "\\s*[x×*ｘ＊]\\s*";
    // 正则的四个捕获组依次是第一边的数字和单位、第二边的数字和单位。
    // 结尾允许接汉字，例如「120×190cm尊享款」，因此尺寸后的「的」可以省略。
    private static final String PAIR = NUMBER + "\\s*" + UNIT + "?" + SEPARATOR + NUMBER + "\\s*" + UNIT + "?(?![a-z0-9.])";
    private static final Pattern WHOLE_VALUE = Pattern.compile(PAIR);
    private static final Pattern OUTSIDE_QUOTES = Pattern.compile(
            "(?:^[\\s、,，+]*(?:的\\s*)?|(?<=[、,，。])\\s*|(?:尺寸|长宽)\\s*(?:是|为|[:=])?\\s*)"
                    + PAIR + "\\s*的?");
    private static final String[] UNIT_NAMES = {"(?:mm|毫米)", "(?:cm|厘米)", "(?:m|米)"};
    // 与 UNIT_NAMES 同序。厘米的小数点向右移动一位得到毫米，米向右移动三位。
    private static final int[] UNIT_SCALES = {0, 1, 3};

    private SkuDimensions() {}

    /**
     * 从引号外的问句提取明确的长宽尺寸。支持句首、分隔符后和「尺寸为」等有标签的写法。
     * 识别出的尺寸及紧跟的「的」从文字中取出，让后续还能把款名和商品词放在各自的字段里。
     *
     * @param text 已统一大小写和全半角、排除引号内容后的文字
     * @param patterns 收集各组尺寸生成的匹配规则，供同一条 SKU 逐组核对
     * @return 提取后留下的问句文字
     */
    static String takeExplicitPairs(String text, List<String> patterns) {
        return OUTSIDE_QUOTES.matcher(text).replaceAll(match -> {
            String pattern = attributePattern(match.group(1), match.group(2), match.group(3), match.group(4));
            if (pattern == null) {
                // 两边都没给单位时保留原词。quoteReplacement 让替换器按字面处理原文里的特殊字符。
                return Matcher.quoteReplacement(match.group());
            }
            patterns.add(pattern);
            return " ";
        });
    }

    /**
     * 判断被引号标出的整段能否作为一组尺寸。只有整段符合长宽写法时才生成规则。
     * 例如「120×190cm」会成为尺寸条件，「尊享款 22cm 厚偏硬」会作为原样的属性片段查找。
     *
     * @param text 用户明确标出的整段规格文字
     * @return 尺寸匹配规则，无法识别为完整尺寸时返回 null
     */
    static String wholeValuePattern(String text) {
        Matcher match = WHOLE_VALUE.matcher(text);
        return match.matches() ? attributePattern(match.group(1), match.group(2), match.group(3), match.group(4)) : null;
    }

    /** 从已解析的数值和单位生成可接受的目录写法，让两个长度作为完整的一组匹配。 */
    private static String attributePattern(String first, String firstUnit, String second, String secondUnit) {
        if (firstUnit == null && secondUnit == null) {
            return null;
        }
        // 「120×190cm」的 cm 同时修饰两边。「120cm×1900mm」则按各自的单位转为毫米。
        BigDecimal firstMm = millimeters(first, firstUnit == null ? secondUnit : firstUnit);
        BigDecimal secondMm = millimeters(second, secondUnit == null ? firstUnit : secondUnit);
        List<String> firstWithUnit = new ArrayList<>();
        List<String> secondWithUnit = new ArrayList<>();
        List<String> sharedUnit = new ArrayList<>();
        // 从同一对毫米值列出毫米、厘米、米的等效写法，兼容目录中两边各带单位或共用一个单位。
        for (int i = 0; i < UNIT_NAMES.length; i++) {
            String left = decimalPattern(firstMm.movePointLeft(UNIT_SCALES[i]));
            String right = decimalPattern(secondMm.movePointLeft(UNIT_SCALES[i]));
            String unit = "\\s*" + UNIT_NAMES[i];
            firstWithUnit.add(left + unit);
            secondWithUnit.add(right + unit);
            sharedUnit.add(left + SEPARATOR + right + unit);
            sharedUnit.add(left + unit + SEPARATOR + right);
        }
        String independentUnits = "(?:" + String.join("|", firstWithUnit) + ")" + SEPARATOR
                + "(?:" + String.join("|", secondWithUnit) + ")";
        // 两端检查英文字母、数字和小数点，避免从更长的编号或数值中截出一个看似相符的尺寸。
        return "(?<![a-z0-9.])(?:" + independentUnits + "|" + String.join("|", sharedUnit) + ")(?![a-z0-9.])";
    }

    private static BigDecimal millimeters(String value, String unit) {
        return new BigDecimal(value).movePointRight(switch (unit) {
            case "m", "米" -> 3;
            case "cm", "厘米" -> 1;
            default -> 0;
        });
    }

    /** 允许前导零和小数末尾的零，并转义小数点。例如 1.2 和 1.20 表示同一个长度。 */
    private static String decimalPattern(BigDecimal value) {
        String number = value.stripTrailingZeros().toPlainString();
        return "0*" + number.replace(".", "\\.") + (number.contains(".") ? "0*" : "(?:\\.0+)?");
    }
}
