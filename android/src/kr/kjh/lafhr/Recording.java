package kr.kjh.lafhr;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Summaries count completed analysis attempts. Missing readings never contribute a zero. */
final class Recording {
    final File file;
    final String mode;
    final long start;
    final int rows, attempts, shown;
    final double mean, median, quality;

    Recording(File file, String mode, long start, int rows, Iterable<JSONObject> points) {
        this.file = file;
        this.mode = mode;
        this.start = start;
        this.rows = rows;
        int count = 0, scores = 0;
        double sum = 0, sqi = 0;
        ArrayList<Double> rates = new ArrayList<>();
        for (JSONObject p : points) {
            if (!p.has("startEpochMs")) continue;
            count++;
            double rate = p.optDouble("bpm", Double.NaN);
            if (p.optBoolean("late") || !Double.isFinite(rate) || rate <= 0) continue;
            rates.add(rate);
            sum += rate;
            double score = p.optDouble("sqi", Double.NaN);
            if (Double.isFinite(score)) { sqi += score; scores++; }
        }
        Collections.sort(rates);
        attempts = count;
        shown = rates.size();
        mean = shown == 0 ? Double.NaN : sum / shown;
        median = shown == 0 ? Double.NaN : (rates.get((shown - 1) / 2) + rates.get(shown / 2)) * .5;
        quality = scores == 0 ? Double.NaN : sqi / scores;
    }

    String title(MainActivity host) {
        String label = mode;
        for (int i = 0; i < MainActivity.MODES.length; i++) {
            if (MainActivity.MODES[i].equals(mode)) label = host.getResources().getStringArray(R.array.capture_modes)[i];
        }
        if ("DIAGNOSTIC".equals(mode)) label = host.getString(R.string.diagnostic);
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM,
                host.getResources().getConfiguration().getLocales().get(0)).format(new Date(start)) + "  ·  " + label;
    }

    String summary(MainActivity host) {
        if ("DIAGNOSTIC".equals(mode)) return file == null ? "" : file.getName();
        String coverage = host.getString(R.string.coverage, shown, attempts,
                attempts == 0 ? "—" : Math.round(100.0 * shown / attempts) + "%");
        if (shown == 0) return coverage;
        return host.getString(R.string.stats, mean, median) + "\n" + coverage
                + (Double.isFinite(quality) ? "  ·  SQI " + Math.round(quality * 100) + "%" : "");
    }

    static final class History {
        final List<Recording> entries = new ArrayList<>();
        int unreadable;
    }

    static History recent(File external, File internal) {
        History history = new History();
        List<File> files = new ArrayList<>();
        for (File folder : new File[]{external, internal}) {
            if (folder == null) continue;
            File[] list = folder.listFiles((dir, name) -> name.startsWith("lafhr_") && name.endsWith(".json"));
            if (list != null) files.addAll(Arrays.asList(list));
        }
        files.sort(Comparator.comparingLong(File::lastModified).reversed());
        for (File f : files) {
            if (history.entries.size() >= 30) break;
            if (f.length() > 8 * 1024 * 1024) { history.unreadable++; continue; }
            try {
                JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                JSONObject meta = root.getJSONObject("meta");
                JSONArray data = root.optJSONArray("lafRows");
                if (data == null) data = root.optJSONArray("lumaRows");
                if (data == null && !root.has("diagnostics")) continue;
                JSONArray estimates = root.optJSONArray("liveEstimates");
                List<JSONObject> points = new ArrayList<>();
                if (estimates != null) {
                    for (int i = 0; i < estimates.length(); i++) points.add(estimates.getJSONObject(i));
                }
                history.entries.add(new Recording(f, meta.optString("mode", ""),
                        meta.optLong("startEpochMs", f.lastModified()), data == null ? 0 : data.length(), points));
            } catch (java.io.IOException | JSONException | SecurityException unreadable) {
                history.unreadable++;
            }
        }
        return history;
    }

    static byte[] encode(JSONObject meta, JSONObject diagnostics, List<JSONObject> estimates,
                         List<MainActivity.SampleRow> rows, List<LumaEstimator.Sample> luma) throws JSONException {
        JSONObject root = new JSONObject();
        root.put("meta", meta);
        root.put("diagnostics", diagnostics);
        boolean hasRows = rows != null || luma != null;
        if (hasRows) root.put("liveEstimates", new JSONArray(estimates));
        String head = root.toString(); // Android returns null when a value cannot be encoded
        if (head == null) throw new JSONException("Unencodable value");
        if (!hasRows) return head.getBytes(StandardCharsets.UTF_8);
        // Write numeric rows directly to avoid retaining thousands of boxed JSON numbers.
        StringBuilder json = new StringBuilder(head);
        json.setLength(json.length() - 1);
        if (luma != null) {
            json.append(",\"lumaRows\":[");
            for (int i = 0; i < luma.size(); i++) {
                LumaEstimator.Sample s = luma.get(i);
                if (i != 0) json.append(',');
                json.append('[').append(s.sensorMs).append(',').append(s.arrivalMs).append(',')
                        .append(s.y).append(',').append(s.cr).append(']');
            }
        } else {
            json.append(",\"lafRows\":[");
            for (int i = 0; i < rows.size(); i++) {
                MainActivity.SampleRow r = rows.get(i);
                if (i != 0) json.append(',');
                json.append('[').append(r.stageIdx).append(',').append(r.trelMs).append(',')
                        .append(r.sensorTsMs).append(',').append(r.monoTsMs).append(',').append(r.hrmDup);
                for (int j = 0; j < 9; j++) {
                    float val = r.hrm != null && j < r.hrm.length && Float.isFinite(r.hrm[j]) ? r.hrm[j] : 0f;
                    json.append(',').append((double) val);
                }
                json.append(',').append(r.validZones).append(',').append(r.medDistMm).append(',')
                        .append(r.afState).append(',').append(r.expUs).append(',').append(r.iso).append(']');
            }
        }
        return json.append("]}").toString().getBytes(StandardCharsets.UTF_8);
    }
}
