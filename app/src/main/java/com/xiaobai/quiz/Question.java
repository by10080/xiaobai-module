package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.List;

/**
 * 职责：一道题的运行期模型（从 JS 抓题结果 / 原生控件兜底抽取出来的统一结构）。
 *   type: single | multi | fill | essay
 *   values: 填空题当前已填内容（可为空）
 *   imageUrls: 题目图片地址（http(s):// 或 data:image/ 或 // 开头）
 */
final class Question {

    static final class Option {
        final String letter;
        final String text;
        boolean selected;

        Option(String letter, String text, boolean selected) {
            this.letter = letter == null ? "" : letter;
            this.text = text == null ? "" : text;
            this.selected = selected;
        }
    }

    String id = "";
    String title = "";
    /** 共享材料（阅读理解文章等），由 extract.js 的 materialOf 启发式抓取，可为空。 */
    String material = "";
    /** 材料是从哪个选择器 / 兄弟节点抓到的（只用于日志排查）。 */
    String materialFrom = "";
    String type = "single";
    boolean selected;
    int blanks;
    boolean hasImages;
    List<String> values = new ArrayList<String>();
    List<String> imageUrls = new ArrayList<String>();
    List<Option> options = new ArrayList<Option>();
    String hash;

    boolean isFill() {
        return "fill".equals(type) || "essay".equals(type);
    }

    boolean isEssay() {
        return "essay".equals(type);
    }

    boolean isMulti() {
        return "multi".equals(type);
    }

    /** 判断题：选项是 正确 / 错误 两个，答案可能是词而不是字母。 */
    boolean isJudge() {
        return "judge".equals(type);
    }

    /** 选项字母 → 选项文本，找不到返回空串。 */
    String optionText(String letter) {
        for (Option o : options) {
            if (o.letter.equalsIgnoreCase(letter)) {
                return o.text;
            }
        }
        return "";
    }

    /** 当前已勾选的字母（按 A..H 顺序拼接）。 */
    String selectedLetters() {
        StringBuilder sb = new StringBuilder();
        for (char c = 'A'; c <= 'H'; c++) {
            for (Option o : options) {
                if (o.selected && o.letter.equalsIgnoreCase(String.valueOf(c))) {
                    sb.append(c);
                    break;
                }
            }
        }
        return sb.toString();
    }
}
