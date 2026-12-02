package forge.web;

import forge.game.card.CardView;
import forge.game.card.CardView.CardStateView;
import java.util.*;
import java.util.regex.*;

/** Structural presentation only. Game actions and characteristics remain engine-owned. */
final class WebCardFace {
    private WebCardFace() {}
    private static final Pattern CHAPTER = Pattern.compile("^([IVX]+(?:[ ,，、]+[IVX]+)*)\\s*[—–－―~～]\\s*(.*)$");
    private static final Pattern CLASS = Pattern.compile("^(.*?)[:：]\\s*(?:Level|等级)\\s*(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEVEL = Pattern.compile("^(?:LEVEL|等级)\\s*(\\d+)(?:\\s*[-–～]\\s*(\\d+)|(\\+))?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOYALTY = Pattern.compile("^[\\[［]?([+−-]?\\d+|[+−-]?X)[\\]］]?\\s*[:：]\\s*(.*)$");
    private static List<String> lines(String text) {
        return Arrays.stream(Objects.toString(text, "").replace("\\n", "\n").split("[\\r\\n]+"))
                .map(String::trim).filter(s -> !s.isEmpty() && !s.startsWith("//")).toList();
    }
    private static int counter(CardView c, String type) {
        if (c.getCounters() == null) return 0;
        return c.getCounters().entrySet().stream().filter(e -> type.equalsIgnoreCase(e.getElement().getName()))
                .mapToInt(e -> e.getCount()).sum();
    }
    static Map<String,Object> presentation(CardView c, CardStateView s, Map<String,Object> ref) {
        Map<String,Object> p = new LinkedHashMap<>();
        String en = Objects.toString(s.getOracleText(), "");
        String text = Objects.toString(ref.getOrDefault("rulesTextZh", en), "");
        var type = s.getType();
        String kind = "normal";
        if (type != null) {
            if (type.hasSubtype("Saga")) kind = "saga";
            else if (type.hasSubtype("Class")) kind = "class";
            else if (type.hasSubtype("Case")) kind = "case";
            else if (type.isPlaneswalker()) kind = "planeswalker";
            else if (type.isBattle()) kind = "battle";
        }
        if (en.matches("(?s).*\\bLEVEL \\d.*")) kind = "leveler";
        p.put("kind", kind);
        p.put("classLevel", c.getClassLevel());
        p.put("lore", counter(c, "Lore"));
        p.put("level", counter(c, "Level"));
        p.put("solved", c.isSolved());
        p.put("prepared", c.getPreparedSpell() != null);
        p.put("unlockedRooms", c.getUnlockedRooms() == null ? List.of() : c.getUnlockedRooms().stream().sorted().toList());
        if (c.getProtectingPlayer() != null) p.put("protectorId", String.valueOf(c.getProtectingPlayer().getId()));
        String linked = c.isRoom() ? "room" : c.isSplitCard() ? "split" : c.hasPreparedSpell() || s.getState() == forge.card.CardStateName.PreparedSpell ? "prepare"
                : c.hasSecondaryState() ? "adventure" : c.isModalCard() ? "modal"
                : c.isDoubleFacedCard() ? "transform" : "";
        if (c.getAlternateState() != null && c.getAlternateState().getState() == forge.card.CardStateName.Meld
                || s.getState() == forge.card.CardStateName.Meld) linked = "meld";
        if ("split".equals(linked) && c.getRightSplitState() != null
                && c.getRightSplitState().getOracleText().startsWith("Aftermath")) linked = "aftermath";
        p.put("linked", linked);
        List<Map<String,Object>> sections = sections(kind, text);
        // A translation without structural markers must not be divided by arbitrary punctuation.
        if (sections.isEmpty() && !"normal".equals(kind)) sections = sections(kind, en);
        if (!sections.isEmpty()) p.put("sections", sections);
        if (s.getKeywords() != null) for (var keyword : s.getKeywords()) {
            if (!keyword.original().startsWith("Prototype:")) continue;
            String[] parts = keyword.original().split(":");
            if (parts.length >= 4) {
                p.put("prototype", Map.of("manaCost", parts[1], "power", parts[2], "toughness", parts[3]));
                int marker = text.indexOf("//PRT-Prototype_Mech//");
                p.put("rulesText", marker >= 0 ? text.substring(0, marker).trim()
                        : text.replaceFirst("(?s)^Prototype[^\\r\\n]*[\\r\\n]+", ""));
            }
        }
        return p;
    }

    /** Resolve token faces using the same edition/collector mapping as Forge's image fetcher. */
    static String tokenImage(CardStateView state) {
        String key = state.getTrackableImageKey();
        if (key == null || !key.startsWith(forge.ImageKeys.TOKEN_PREFIX)) return "";
        boolean back = key.endsWith(forge.ImageKeys.BACKFACE_POSTFIX);
        if (back) key = key.substring(0, key.length() - forge.ImageKeys.BACKFACE_POSTFIX.length());
        String[] parts = key.substring(2).split("\\|");
        if (parts.length < 2) return "";
        var edition = forge.StaticData.instance().getEditions().get(parts[1]);
        if (edition == null) return "";
        String collector = parts.length > 2 ? parts[2] : edition.getTokens().get(parts[0]).stream()
                .map(forge.card.CardEdition.EditionEntry::collectorNumber).filter(Objects::nonNull).filter(s -> !s.isBlank()).sorted().findFirst().orElse("");
        if (collector.isBlank()) return "";
        return forge.localinstance.properties.ForgeConstants.URL_PIC_SCRYFALL_DOWNLOAD
                + forge.util.ImageUtil.getScryfallTokenDownloadUrl(collector, edition.getTokensCode(), edition.getCardsLangCode(), back ? "back" : "front");
    }
    static List<Map<String,Object>> sections(String kind, String text) {
        List<Map<String,Object>> result = new ArrayList<>();
        Map<String,Object> current = null;
        StringBuilder body = new StringBuilder();
        List<String> ls = lines(text);
        for (int i = 0; i < ls.size(); i++) {
            String line = ls.get(i);
            Matcher chapter = CHAPTER.matcher(line), cls = CLASS.matcher(line), level = LEVEL.matcher(line), loyalty = LOYALTY.matcher(line);
            Map<String,Object> next = null;
            if (kind.equals("saga") && chapter.matches()) {
                next = new LinkedHashMap<>(Map.of("badge", chapter.group(1), "kind", "chapter")); line = chapter.group(2);
            } else if (kind.equals("class") && cls.matches()) {
                next = new LinkedHashMap<>(Map.of("badge", cls.group(2), "cost", cls.group(1), "kind", "classLevel")); line = "";
            } else if (kind.equals("leveler") && level.matches()) {
                next = new LinkedHashMap<>(Map.of("badge", line, "min", Integer.parseInt(level.group(1)),
                        "max", level.group(2) == null ? Integer.MAX_VALUE : Integer.parseInt(level.group(2)), "kind", "level")); line = "";
                if (i + 1 < ls.size() && ls.get(i + 1).matches("[\\d*]+/[\\d*]+")) next.put("pt", ls.get(++i));
            } else if (kind.equals("planeswalker") && loyalty.matches()) {
                next = new LinkedHashMap<>(Map.of("badge", loyalty.group(1).replace('−', '-'), "kind", "loyalty")); line = loyalty.group(2);
            } else if (kind.equals("case") && line.matches("^(To solve|To Solve|Solved|侦办|侦结)\\s*[—～~：:－].*")) {
                int at = 0; while (at < line.length() && "—～~：:－".indexOf(line.charAt(at)) < 0) at++;
                String heading = line.substring(0, at);
                next = new LinkedHashMap<>(Map.of("badge", heading, "kind", heading.equalsIgnoreCase("Solved") || heading.equals("侦结") ? "solved" : "solve"));
                line = line.substring(at + 1);
            }
            if (next != null) {
                if (current != null || !body.isEmpty()) {
                    if (current == null) current = new LinkedHashMap<>(Map.of("kind", "base"));
                    current.put("text", body.toString().trim()); result.add(current);
                }
                current = next; body.setLength(0);
            }
            if (!line.isEmpty()) { if (!body.isEmpty()) body.append('\n'); body.append(line); }
        }
        if (current != null) { current.put("text", body.toString().trim()); result.add(current); }
        // No recognized section: let the common text renderer retain the original text.
        return result;
    }
}
