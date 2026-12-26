package dev.codexlan.remote;

final class ModelPresentation {
    static boolean applied(org.json.JSONObject request, org.json.JSONObject settings, String effortKey) {
        return settings != null && !request.optString("model").isEmpty()
            && request.optString("model").equals(settings.optString("model"))
            && !request.optString("effort").isEmpty()
            && request.optString("effort").equals(settings.optString(effortKey))
            && (!request.has("serviceTier") || request.optString("serviceTier").equals(settings.optString("serviceTier")));
    }

    static boolean appliedToThread(org.json.JSONObject request, org.json.JSONObject thread) {
        return thread != null && thread.optBoolean("ready") && !thread.optBoolean("historyPending")
            && !thread.optBoolean("metadataOnly") && request.optString("threadId").equals(thread.optString("id"))
            && applied(request, thread, "reasoningEffort");
    }

    static org.json.JSONObject currentSettings(org.json.JSONObject supplied, org.json.JSONObject thread) {
        org.json.JSONObject result;
        try {
            result = supplied == null ? new org.json.JSONObject() : new org.json.JSONObject(supplied.toString());
            if (thread == null || thread.optString("model").trim().isEmpty()) return result;
            result.put("model", thread.optString("model"));
            String effort = thread.optString("reasoningEffort").trim();
            if (!effort.isEmpty()) result.put("effort", effort);
            String serviceTier = thread.optString("serviceTier").trim();
            if (!serviceTier.isEmpty()) result.put("serviceTier", serviceTier);
        } catch (org.json.JSONException ignored) {
            return supplied == null ? new org.json.JSONObject() : supplied;
        }
        return result;
    }

    static org.json.JSONObject currentModel(org.json.JSONArray models, org.json.JSONObject current) {
        if (models == null || models.length() == 0) return null;
        String currentId = current == null ? "" : current.optString("model").trim();
        if (currentId.isEmpty()) return models.optJSONObject(0);
        for (int i = 0; i < models.length(); i++) {
            org.json.JSONObject model = models.optJSONObject(i);
            if (model != null && currentId.equals(model.optString("model"))) return model;
        }
        return null;
    }

    static boolean sameSettings(org.json.JSONObject left, org.json.JSONObject right) {
        return value(left, "model").equals(value(right, "model"))
            && value(left, "effort").equals(value(right, "effort"))
            && value(left, "serviceTier").equals(value(right, "serviceTier"));
    }

    static boolean sameCatalog(org.json.JSONArray left, org.json.JSONArray right) {
        return left == right || (left != null && right != null && left.length() == right.length()
            && left.toString().equals(right.toString()));
    }

    private static String value(org.json.JSONObject object, String key) {
        return object == null ? "" : object.optString(key).trim();
    }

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
    static boolean isRouteId(String value) {
        return value.matches("(?i)cpx-route-[a-z0-9-]+");
    }

    static String displayModel(String value, String routedProvider) {
        int slash = value.indexOf('/');
        boolean routed = slash > 0 && isRouteId(value.substring(0, slash));
        if (routed) value = value.substring(slash + 1);
        int suffix = value.lastIndexOf('（');
        if (suffix > 0 && value.endsWith("）")) {
            if (!isRouteId(value.substring(suffix + 1, value.length() - 1))) return value;
            value = value.substring(0, suffix).trim();
            routed = true;
        }
        if (!routed || routedProvider.isEmpty() || isRouteId(routedProvider)) return value;
        return value + "（" + routedProvider + "）";
    }

    static String compactName(String value) {
        value = displayModel(value, "");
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
    static String name(String value){return displayModel(value, "").replaceFirst("(?i)^gpt-","GPT-").replaceFirst("-(?i:sol|astra|luna|terra)$"," "+family(value));}
    private static String family(String value){String last=value.substring(value.lastIndexOf('-')+1);return last.isEmpty()?last:Character.toUpperCase(last.charAt(0))+last.substring(1).toLowerCase(java.util.Locale.ROOT);}
    static String effort(String value){switch(value){case "none":return "无";case "minimal":return "最低";case "low":return "轻度";case "medium":return "中";case "high":return "高";case "xhigh":return "极高";case "max":return "Max";case "ultra":return "Ultra";default:return value;}}
    static String speed(String description){return description.contains("2x")?"2 倍速度，用量更高":"1.5 倍速，增加使用量";}
}
