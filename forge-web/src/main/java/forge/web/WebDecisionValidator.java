package forge.web;

import java.util.*;

/** Validate the complete answer before releasing a parked rules-engine call. */
final class WebDecisionValidator {
    private WebDecisionValidator() {}
    static void validate(Map<String,Object> d, int[] picks, String value) {
        String type = String.valueOf(d.get("type"));
        List<?> options = (List<?>)d.getOrDefault("options", List.of());
        int[] selected = picks == null ? new int[0] : picks;
        if (Set.of("repeat","mode").contains(String.valueOf(d.get("browser"))) && d.containsKey("modeCosts")) {
            require("choose".equals(type) && value == null, "模式回复无效");
            require(selected.length >= number(d,"min",0) && selected.length <= number(d,"max",0), "选择数量不符");
            List<?> costs = (List<?>)d.get("modeCosts");
            Set<Integer> modes = new HashSet<>();
            long spent = 0;
            for (int idx : selected) {
                require(idx >= 0 && idx < options.size(), "模式超出范围");
                require(modes.add(idx) || Boolean.TRUE.equals(d.get("allowRepeat")), "模式不能重复选择");
                spent += ((Number)costs.get(idx)).intValue();
            }
            require(spent <= number(d,"modeBudget",0), "模式费用超出允许范围");
            return;
        }
        if ("split".equals(type)) {
            int count = number(d, "pileCount", 0);
            require(count > 0 && selected.length == 0 && value != null, "分堆回复无效");
            String[] destinations = value.isEmpty() ? new String[0] : value.split(",", -1);
            require(destinations.length == options.size(), "每张牌都需要分堆");
            for (String destination : destinations) {
                int pile = integer(destination);
                require(pile >= 0 && pile < count, "牌堆超出范围");
            }
            return;
        }
        Set<Integer> seen = new HashSet<>();
        for (int idx : selected) require(idx >= 0 && idx < options.size() && seen.add(idx), "选择重复或超出范围");
        if ("libraryPosition".equals(type)) {
            require(options.size() == 1 && selected.length == 1 && selected[0] == 0, "请安排指定的卡牌");
            int position = integer(value);
            require(position >= 0 && position < ((List<?>)d.get("positions")).size(), "牌库位置无效");
        } else if (Set.of("partition", "reorder", "arrange").contains(type)) {
            if ("partition".equals(type) && value != null && !value.isBlank()) {
                for (String token : value.split(",", -1)) {
                    int idx = integer(token); require(idx >= 0 && idx < options.size() && seen.add(idx), "卡牌分区无效");
                }
            }
            require(seen.size() == options.size(), "每张牌都需要安排去向");
            if ("arrange".equals(type)) validatePositions(d, selected, options.size());
        } else if ("amount".equals(type)) {
            if ("skip".equals(value)) { require(Boolean.TRUE.equals(d.get("maySkip")), "不能跳过分配"); return; }
            require(value != null, "请分配数量");
            String[] values = value.split(",", -1); require(values.length == options.size(), "目标数量不一致");
            List<?> limits = (List<?>)d.get("limits");
            long sum = 0; int minimum = Boolean.TRUE.equals(d.get("atLeastOne")) ? 1 : 0;
            for (int i = 0; i < values.length; i++) {
                int n = integer(values[i]);
                require(n >= minimum && n <= (limits == null ? number(d,"amount",0) : ((Number)limits.get(i)).intValue()), "分配超出允许范围");
                sum += n;
            }
            require(sum == number(d,"amount",0), "分配总数不符");
            List<?> lethal = (List<?>)d.get("lethal");
            if (lethal != null) {
                boolean survivor = false;
                for (int i = 0; i < values.length; i++) {
                    int n = integer(values[i]);
                    if (survivor && (Boolean.TRUE.equals(d.get("orderedDamage"))
                            || (i == lethal.size() && Boolean.TRUE.equals(d.get("requireLethalBeforeDefender")))))
                        require(n == 0, "需要先分配致命伤害");
                    if (i < lethal.size()) survivor |= n < ((Number)lethal.get(i)).intValue();
                }
            }
        } else if ("input".equals(type)) {
            if ("cancel".equals(value) && "xValue".equals(d.get("browser"))) {
                require(selected.length == 0 && Boolean.TRUE.equals(d.get("canCancel")), "当前不能取消 X 的选择");
                return;
            }
            if (Boolean.TRUE.equals(d.get("numeric"))) {
                int n = integer(value);
                require(n >= number(d,"valueMin",Integer.MIN_VALUE) && n <= number(d,"valueMax",Integer.MAX_VALUE), "数量超出范围");
            } else if (!options.isEmpty() && value != null) {
                require(options.stream().anyMatch(o -> value.equals(((Map<?,?>)o).get("label"))), "请输入列表中的有效选项");
            }
        } else if (!"reveal".equals(type)) {
            int min = Math.max(0, number(d,"min",0)), max = number(d,"max", options.size());
            require(selected.length >= min && selected.length <= max, "选择数量不符");
        }
    }
    private static void validatePositions(Map<String,Object> d, int[] order, int count) {
        Set<Integer> movable = new HashSet<>();
        for (Object item : (List<?>)d.get("movable")) movable.add(((Number)item).intValue());
        int previous = -1, firstFixed = count, lastFixed = -1;
        for (int pos = 0; pos < order.length; pos++) if (!movable.contains(order[pos])) {
            require(order[pos] > previous, "固定牌的顺序不能改变"); previous = order[pos];
            firstFixed = Math.min(firstFixed, pos); lastFixed = pos;
        }
        if (Boolean.TRUE.equals(d.get("toAnywhere"))) return;
        for (int pos = 0; pos < order.length; pos++) if (movable.contains(order[pos])) {
            require((pos < firstFixed && Boolean.TRUE.equals(d.get("toTop")))
                    || (pos > lastFixed && Boolean.TRUE.equals(d.get("toBottom"))), "这张牌不能放在该位置");
        }
    }
    private static int number(Map<String,Object> d, String key, int fallback) { Object v=d.get(key); return v instanceof Number n ? n.intValue() : fallback; }
    private static int integer(String value) {
        try { return Integer.parseInt(value == null ? "" : value.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("请输入有效整数"); }
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}
