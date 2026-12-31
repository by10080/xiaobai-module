package com.xiaobai.quiz;

import android.app.Activity;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 职责：原生控件兜底（页面不是 WebView 时）。
 *   - extract()：按 TextView 文本里的 A/B/C 选项字母切出题目，按类名/文本判单多选，按 isSelected/类名判已选；
 *               找不到选项时按 EditText 兜底成填空题。
 *   - clickOption()：按「字母 + 选项文本」在控件树里找到选项，tapAt 中心 → performClick → callOnClick → 向上 3 层
 *   - clickNext()：找文本长度 ≤8 且含「下一题」的可见可用控件并点击
 * 这就是「点击三路径」里的第三条（原生 performClick / callOnClick / 向上 3 层找监听父节点）。
 */
final class NativeExtractor {

    /** 控件树遍历深度上限（与 WebView 那一层同一个上限）。 */
    static final int MAX_DEPTH = 40;
    /** 原生「下一题」文本长度上限。 */
    static final int NEXT_TEXT_MAX_LEN = 8;
    /** 向上找可点击父节点的层数。 */
    static final int CLICKABLE_UP_LEVELS = 3;
    /** 选项文本最长字数（超出视为题目正文，不当选项）。 */
    static final int OPTION_TEXT_MAX_LEN = 200;
    /** 题块前一段文本 >= 这个长度就当成共享材料（阅读理解文章）。 */
    static final int MATERIAL_MIN_LEN = 200;
    /** 材料 / 题干各自的字符上限（与 extract.js 的 CAP_TITLE 一致）。 */
    static final int MATERIAL_MAX_LEN = 6000;
    static final int TITLE_MAX_LEN = 12000;

    private static final Pattern OPTION_HEAD = Pattern.compile("^\\s*([A-Ha-h])\\s*[\\.、:：．)）]?\\s*(.*)$", Pattern.DOTALL);

    private NativeExtractor() {
    }

    private static final class Item {
        final String text;
        final TextView view;

        Item(String text, TextView view) {
            this.text = text;
            this.view = view;
        }
    }

    // ---------- 抽取 ----------

    static List<Question> extract(Activity activity) {
        List<Question> out = new ArrayList<Question>();
        if (activity == null || activity.getWindow() == null) {
            return out;
        }
        List<Item> items = new ArrayList<Item>();
        List<EditText> fields = new ArrayList<EditText>();
        collect(activity.getWindow().getDecorView(), items, fields, 0);
        Question choice = buildChoice(items);
        if (choice != null) {
            out.add(choice);
        }
        if (out.isEmpty()) {
            Question fill = buildFill(fields, items);
            if (fill != null) {
                out.add(fill);
            }
        }
        return out;
    }

    private static void collect(View v, List<Item> items, List<EditText> fields, int depth) {
        if (v == null || depth > MAX_DEPTH) {
            return;
        }
        if (v.getVisibility() != View.VISIBLE || !v.isShown()) {
            return;
        }
        if (v instanceof EditText) {
            fields.add((EditText) v);
        } else if (v instanceof TextView) {
            String text = clean(((TextView) v).getText());
            if (!text.isEmpty()) {
                items.add(new Item(text, (TextView) v));
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collect(g.getChildAt(i), items, fields, depth + 1);
            }
        }
    }

    private static Question buildChoice(List<Item> items) {
        if (items.size() < 3) {
            return null;
        }
        int aIndex = -1;
        for (int i = 0; i < items.size(); i++) {
            String t = items.get(i).text;
            if (t.length() > OPTION_TEXT_MAX_LEN) {
                continue;
            }
            Matcher m = OPTION_HEAD.matcher(t);
            if (m.matches() && "A".equalsIgnoreCase(m.group(1)) && hasLetterAfter(items, i, 'B')) {
                aIndex = i;
                break;
            }
        }
        if (aIndex < 0) {
            return null;
        }
        // 材料（阅读理解文章）在题干前面：A 之前的文本里，长度 >= MATERIAL_MIN_LEN 的算材料，
        // 其余（最后那段）算题干；全都很短就按原样整段当题干。
        int stemStart = 0;
        for (int i = 0; i < aIndex; i++) {
            String t = items.get(i).text;
            if (t != null && t.length() >= MATERIAL_MIN_LEN) {
                stemStart = i + 1;
            }
        }
        StringBuilder matText = new StringBuilder();
        for (int i = 0; i < stemStart; i++) {
            if (matText.length() > 0) {
                matText.append(' ');
            }
            matText.append(items.get(i).text);
        }
        StringBuilder title = new StringBuilder();
        for (int i = stemStart; i < aIndex; i++) {
            if (title.length() > 0) {
                title.append(' ');
            }
            title.append(items.get(i).text);
        }
        if (title.length() == 0) {
            matText.setLength(0);
            for (int i = 0; i < aIndex; i++) {
                if (title.length() > 0) {
                    title.append(' ');
                }
                title.append(items.get(i).text);
            }
        }
        String titleText = AnswerParser.clamp(title.toString().trim(), TITLE_MAX_LEN);
        if (titleText.isEmpty()) {
            return null;
        }
        Question q = new Question();
        q.id = "native_" + SystemClock.uptimeMillis();
        q.title = titleText;
        q.material = AnswerParser.clamp(matText.toString().trim(), MATERIAL_MAX_LEN);
        q.materialFrom = q.material.isEmpty() ? "" : "native-long-text";
        q.type = "single";
        // 选项：从 A 开始连续取
        char expect = 'A';
        for (int i = aIndex; i < items.size(); i++) {
            String t = items.get(i).text;
            if (t.length() > OPTION_TEXT_MAX_LEN) {
                continue;
            }
            Matcher m = OPTION_HEAD.matcher(t);
            if (!m.matches()) {
                continue;
            }
            String letter = m.group(1).toUpperCase();
            if (letter.charAt(0) != expect) {
                continue;
            }
            String text = m.group(2) == null ? "" : m.group(2).trim();
            if (text.isEmpty()) {
                text = letter;
            }
            boolean selected = isSelectedView(items.get(i).view);
            q.options.add(new Question.Option(letter, text, selected));
            if (selected) {
                q.selected = true;
            }
            expect = (char) (letter.charAt(0) + 1);
            if (expect > 'H') {
                break;
            }
        }
        if (q.options.size() < 2) {
            return null;
        }
        String joined = titleText + " " + q.title;
        for (Item it : items) {
            joined = joined + " " + it.text;
        }
        if (joined.contains("多选") || joined.contains("checkbox")) {
            q.type = "multi";
        }
        return q;
    }

    private static boolean hasLetterAfter(List<Item> items, int from, char want) {
        for (int i = from + 1; i < items.size(); i++) {
            String t = items.get(i).text;
            if (t.length() > OPTION_TEXT_MAX_LEN) {
                continue;
            }
            Matcher m = OPTION_HEAD.matcher(t);
            if (m.matches() && String.valueOf(want).equalsIgnoreCase(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    private static Question buildFill(List<EditText> fields, List<Item> items) {
        List<EditText> valid = new ArrayList<EditText>();
        for (EditText e : fields) {
            if (e.isShown() && e.isEnabled()) {
                String hint = clean(e.getHint());
                // 搜索框（明显带搜索语义）不当成答题框
                if (hint.contains("搜索") || hint.contains("search")) {
                    continue;
                }
                valid.add(e);
            }
        }
        if (valid.isEmpty()) {
            return null;
        }
        StringBuilder title = new StringBuilder();
        StringBuilder mat = new StringBuilder();
        for (Item it : items) {
            if (it.text.length() < 3) {
                continue;
            }
            StringBuilder dst = it.text.length() >= MATERIAL_MIN_LEN ? mat : title;
            if (dst.length() > 0) {
                dst.append(' ');
            }
            dst.append(it.text);
        }
        Question q = new Question();
        q.id = "native_fill_" + SystemClock.uptimeMillis();
        q.material = AnswerParser.clamp(mat.toString().trim(), MATERIAL_MAX_LEN);
        q.materialFrom = q.material.isEmpty() ? "" : "native-long-text";
        q.title = AnswerParser.clamp(title.toString().trim(), TITLE_MAX_LEN);
        q.blanks = valid.size();
        q.type = "fill";
        int filled = 0;
        for (EditText e : valid) {
            String text = clean(e.getText());
            q.values.add(text);
            if (!text.isEmpty()) {
                filled++;
            }
        }
        q.selected = filled >= q.blanks;
        return q;
    }

    private static boolean isSelectedView(TextView v) {
        View v2 = v;
        for (int i = 0; i < 3 && v2 != null; i++) {
            try {
                if (v2.isSelected() || v2.isActivated()) {
                    return true;
                }
                String cls = v2.getClass().getName().toLowerCase();
                if (cls.contains("checked") || cls.contains("selected")) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            v2 = v2.getParent() instanceof View ? (View) v2.getParent() : null;
        }
        return false;
    }

    // ---------- 点击 ----------

    static boolean clickOption(Activity activity, String letter, String optionText) {
        if (activity == null || activity.getWindow() == null || letter == null) {
            return false;
        }
        List<Item> items = new ArrayList<Item>();
        collect(activity.getWindow().getDecorView(), items, new ArrayList<EditText>(), 0);
        String want = letter.toUpperCase();
        for (Item it : items) {
            String t = it.text;
            if (t.length() > OPTION_TEXT_MAX_LEN) {
                continue;
            }
            Matcher m = OPTION_HEAD.matcher(t);
            if (!m.matches() || !want.equals(m.group(1).toUpperCase())) {
                continue;
            }
            // 命中：首字母相同且（文本无歧义 or 选项正文包含在控件文本里）
            if (optionText != null && !optionText.trim().isEmpty()) {
                String body = m.group(2) == null ? "" : m.group(2).trim();
                String needle = optionText.trim();
                if (!body.contains(needle) && !needle.contains(body)) {
                    continue;
                }
            }
            View target = findClickable(it.view);
            if (target != null && performNativeClick(target)) {
                return true;
            }
        }
        return false;
    }

    static boolean clickNext(Activity activity) {
        if (activity == null || activity.getWindow() == null) {
            return false;
        }
        List<Item> items = new ArrayList<Item>();
        collect(activity.getWindow().getDecorView(), items, new ArrayList<EditText>(), 0);
        for (Item it : items) {
            String t = it.text.replaceAll("\\s+", "");
            if (t.length() > NEXT_TEXT_MAX_LEN || !t.contains("下一题")) {
                continue;
            }
            if (it.view.isEnabled() && it.view.isShown()) {
                View target = findClickable(it.view);
                if (target != null && performNativeClick(target)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 从控件本身往上最多 CLICKABLE_UP_LEVELS 层找「看起来可点」的节点。 */
    static View findClickable(View v) {
        View cur = v;
        for (int i = 0; i < CLICKABLE_UP_LEVELS && cur != null; i++) {
            try {
                if (cur.isClickable() || cur.hasOnClickListeners()) {
                    return cur;
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return v;
    }

    /** 原生点击：先坐标按下抬起，再 performClick，再 callOnClick，最后向上 3 层。 */
    static boolean performNativeClick(View view) {
        if (view == null) {
            return false;
        }
        if (view.getWidth() > 0 && view.getHeight() > 0
                && tapAt(view, view.getWidth() / 2.0f, view.getHeight() / 2.0f)) {
            return true;
        }
        try {
            if (view.performClick()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (view.hasOnClickListeners()) {
                view.callOnClick();
                return true;
            }
        } catch (Throwable ignored) {
        }
        View parent = view.getParent() instanceof View ? (View) view.getParent() : null;
        for (int i = 0; i < CLICKABLE_UP_LEVELS && parent != null; i++) {
            try {
                if (parent.performClick()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                if (parent.hasOnClickListeners()) {
                    parent.callOnClick();
                    return true;
                }
            } catch (Throwable ignored) {
            }
            parent = parent.getParent() instanceof View ? (View) parent.getParent() : null;
        }
        return false;
    }

    /** 在 view 的局部坐标 (x,y) 上派发 DOWN / UP（间隔 TAP_GAP_MS）。 */
    static boolean tapAt(View view, float x, float y) {
        if (view == null) {
            return false;
        }
        try {
            int w = view.getWidth();
            int h = view.getHeight();
            if (w <= 0 || h <= 0 || x < 0 || y < 0 || x > w || y > h) {
                return false;
            }
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent up = MotionEvent.obtain(now, now + AutoAnswer.TAP_GAP_MS, MotionEvent.ACTION_UP, x, y, 0);
            boolean handled = view.dispatchTouchEvent(down);
            handled |= view.dispatchTouchEvent(up);
            down.recycle();
            up.recycle();
            return handled;
        } catch (Throwable t) {
            return false;
        }
    }

    static String clean(CharSequence cs) {
        if (cs == null) {
            return "";
        }
        return TextUtils.isEmpty(cs) ? "" : String.valueOf(cs).replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }

    // ---------- 填空（原生） ----------

    /** 把答案按顺序写进原生 EditText（搜索框会被跳过）。返回是否至少填了一个。 */
    static boolean fillFields(Activity activity, List<String> answers) {
        if (activity == null || activity.getWindow() == null || answers == null) {
            return false;
        }
        List<Item> items = new ArrayList<Item>();
        List<EditText> fields = new ArrayList<EditText>();
        collect(activity.getWindow().getDecorView(), items, fields, 0);
        List<EditText> valid = new ArrayList<EditText>();
        for (EditText e : fields) {
            if (!e.isShown() || !e.isEnabled()) {
                continue;
            }
            String hint = clean(e.getHint());
            if (hint.contains("搜索") || hint.contains("search")) {
                continue;
            }
            valid.add(e);
        }
        if (valid.isEmpty()) {
            return false;
        }
        int n = 0;
        for (int i = 0; i < valid.size() && i < answers.size(); i++) {
            String value = answers.get(i) == null ? "" : answers.get(i);
            EditText e = valid.get(i);
            try {
                e.requestFocus();
                e.setText(value);
                e.setSelection(e.getText() == null ? 0 : e.getText().length());
                n++;
            } catch (Throwable ignored) {
            }
        }
        return n > 0;
    }
}
