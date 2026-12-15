package dev.codexlan.remote;

final class ModelPresentation {
    static org.json.JSONArray sliderEfforts(org.json.JSONArray available, String current, String defaultEffort) {
        boolean hasUltra = false;
        boolean persistent = false;
        for (int i = 0; i < available.length(); i++) {
            if ("ultra".equals(available.optString(i))) hasUltra = true;
        }
        org.json.JSONArray result = new org.json.JSONArray();
        for (int i = 0; i < available.length(); i++) {
            String value = available.optString(i);
            if ("persistent".equals(value)) {
                persistent = true;
                continue;
            }
            if (hasUltra && "max".equals(value) && !"max".equals(current) && !"max".equals(defaultEffort)) continue;
            result.put(value);
        }
        if (persistent) result.put("persistent");
        return result;
    }
    static String compactName(String value) {
        int suffix = value.indexOf('（');
        int slash = value.indexOf('/');
        String model = suffix < 0 ? value : value.substring(0, suffix).trim();
        String provider = suffix < 0 ? "" : value.substring(suffix);
        if (slash > 0 && slash < model.length() && model.substring(slash + 1).matches("(?i)gpt-\\d.*")) {
            if (provider.isEmpty()) provider = "（" + model.substring(0, slash) + "）";
            model = model.substring(slash + 1);
        }
        return name(model).replaceFirst("^GPT-(?=\\d)", "") + provider;
    }
    static String name(String value){return value.replaceFirst("(?i)^gpt-","GPT-").replaceFirst("-(?i:sol|astra|luna|terra)$"," "+family(value));}
    private static String family(String value){String last=value.substring(value.lastIndexOf('-')+1);return last.isEmpty()?last:Character.toUpperCase(last.charAt(0))+last.substring(1).toLowerCase(java.util.Locale.ROOT);}
    static String effort(String value){switch(value){case "none":return "无";case "minimal":return "最低";case "low":return "轻度";case "medium":return "中";case "high":return "高";case "xhigh":return "极高";case "max":return "Max";case "ultra":return "Ultra";default:return value;}}
    static String speed(String description){return description.contains("2x")?"2 倍速度，用量更高":"1.5 倍速，增加使用量";}
}
