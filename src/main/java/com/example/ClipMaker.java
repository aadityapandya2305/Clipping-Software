package com.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;


public class ClipMaker {

    static final ObjectMapper M = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static final int AUDIO_CHUNK_SEC = 1200;
    static final int PART_SIZE = 400;        
    static final int MIN_SCORE = 7;          
    static final double MIN_SEC = 25;        
    static final double MAX_SEC = 130;       
    static final double PAD = 0.3;           

    record Clip(int startIdx, int endIdx, String title, int score, String reason) {}
    record Cut(double start, double end, Clip clip) {}

    static final String PROMPT = """

            TRANSCRIPT:
            """;

    public static void main(String[] args) throws Exception {
        Path video = Path.of(args.length > 0 ? args[0] : "video.mp4");
        if (!Files.exists(video)) {
            throw new IllegalStateException("Video not found: " + video.toAbsolutePath());
        }

        JsonNode segs = loadSegments(video);
        System.out.println("Transcript segments: " + segs.size());

        List<Path> clipFiles = findClipFiles();
        if (clipFiles.isEmpty()) {
            writePromptFiles(segs);
            return;
        }

        List<Clip> clips = readClips(clipFiles);
        System.out.println("Clips read from files: " + clips.size());
        List<Cut> cuts = validate(clips, segs);
        System.out.println("Clips after filtering: " + cuts.size());
        if (cuts.isEmpty()) {
            System.out.println("Nothing to cut. Check your clips*.json files or lower MIN_SCORE.");
            return;
        }
        cutClips(video, cuts);
        System.out.println("Done. Clips are in the 'clips' folder.");
    }


    static JsonNode loadSegments(Path video) throws Exception {
        Path cache = Path.of("transcript.json");
        if (!Files.exists(cache)) {
            requireEnv("GROQ_API_KEY");

            if (!Files.exists(Path.of("audio.mp3"))) {
                System.out.println("Extracting audio...");
                run("ffmpeg", "-y", "-i", video.toString(), "-vn", "-ac", "1",
                        "-ar", "16000", "-b:a", "32k", "audio.mp3");
            }

            List<Path> parts = splitAudio();
            System.out.println("Audio split into " + parts.size() + " parts");

            ArrayNode all = M.createArrayNode();
            for (int i = 0; i < parts.size(); i++) {
                Path chunkCache = Path.of("transcript_chunk_" + (i + 1) + ".json");
                JsonNode result;
                if (Files.exists(chunkCache)) {
                    System.out.println("Part " + (i + 1) + "/" + parts.size() + ": using saved transcript");
                    result = M.readTree(Files.readString(chunkCache, StandardCharsets.UTF_8));
                } else {
                    System.out.println("Transcribing part " + (i + 1) + "/" + parts.size() + "...");
                    result = transcribeWithRetry(parts.get(i));
                    Files.writeString(chunkCache, M.writeValueAsString(result), StandardCharsets.UTF_8);
                }

                double offset = (double) i * AUDIO_CHUNK_SEC;
                JsonNode partSegs = result.get("segments");
                if (partSegs == null) continue;
                for (JsonNode s : partSegs) {
                    String text = s.get("text").asText().trim();
                    if (text.isEmpty()) continue;
                    ObjectNode n = M.createObjectNode();
                    n.put("start", s.get("start").asDouble() + offset);
                    n.put("end", s.get("end").asDouble() + offset);
                    n.put("text", text);
                    all.add(n);
                }
            }

            ObjectNode merged = M.createObjectNode();
            merged.set("segments", all);
            Files.writeString(cache, M.writeValueAsString(merged), StandardCharsets.UTF_8);
        }

        JsonNode segs = M.readTree(Files.readString(cache, StandardCharsets.UTF_8)).get("segments");
        if (segs == null || segs.size() == 0) {
            throw new IllegalStateException("transcript.json has no segments. Delete it and retry.");
        }
        return segs;
    }

    static List<Path> splitAudio() throws Exception {
        List<Path> parts = listAudioParts();
        if (parts.isEmpty()) {
            run("ffmpeg", "-y", "-i", "audio.mp3", "-f", "segment",
                    "-segment_time", String.valueOf(AUDIO_CHUNK_SEC),
                    "-c", "copy", "audio_part_%03d.mp3");
            parts = listAudioParts();
        }
        if (parts.isEmpty()) {
            throw new IllegalStateException("Audio splitting produced no files");
        }
        return parts;
    }

    static List<Path> listAudioParts() throws Exception {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Path.of("."), "audio_part_*.mp3")) {
            for (Path f : ds) files.add(f);
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    static JsonNode transcribeWithRetry(Path audio) throws Exception {
        for (int attempt = 1; attempt <= 4; attempt++) {
            try {
                return transcribe(audio);
            } catch (RuntimeException e) {
                String msg = String.valueOf(e.getMessage());
                boolean retryable = msg.contains("error 502") || msg.contains("error 503")
                        || msg.contains("error 429");
                if (!retryable || attempt == 4) throw e;
                System.out.println("Groq busy (attempt " + attempt + "), retrying in "
                        + (attempt * 20) + "s...");
                Thread.sleep(attempt * 20_000L);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    static JsonNode transcribe(Path audio) throws Exception {
        String boundary = "----Boundary" + System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        addField(out, boundary, "model", "whisper-large-v3");
        addField(out, boundary, "language", "hi");
        addField(out, boundary, "response_format", "verbose_json");

        out.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\""
                + audio.getFileName() + "\"\r\n"
                + "Content-Type: audio/mpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(Files.readAllBytes(audio));
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("https://api.groq.com/openai/v1/audio/transcriptions"))
                .header("Authorization", "Bearer " + System.getenv("GROQ_API_KEY"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofMinutes(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();

        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Groq error " + resp.statusCode() + ": " + resp.body());
        }
        return M.readTree(resp.body());
    }

    static void addField(ByteArrayOutputStream out, String boundary, String name, String value) throws Exception {
        out.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }


    static void writePromptFiles(JsonNode segs) throws Exception {
        int parts = (int) Math.ceil(segs.size() / (double) PART_SIZE);
        for (int p = 0; p < parts; p++) {
            int from = p * PART_SIZE;
            int to = Math.min(from + PART_SIZE, segs.size()) - 1;

            StringBuilder sb = new StringBuilder(PROMPT.formatted(from, to));
            for (int i = from; i <= to; i++) {
                JsonNode s = segs.get(i);
                sb.append(String.format("[%d | %.0fs] %s%n", i,
                        s.get("start").asDouble(), s.get("text").asText().trim()));
            }
            String name = "for_claude_part" + (p + 1) + ".txt";
            Files.writeString(Path.of(name), sb.toString(), StandardCharsets.UTF_8);
            System.out.println("Wrote " + name + "  (segments " + from + " to " + to + ")");
        }

        System.out.println();
        System.out.println("NEXT STEPS:");
        System.out.println("1. Open each for_claude_partN.txt, select all, copy.");
        System.out.println("2. Paste it into a NEW chat on claude.ai and send. Use a separate chat per part.");
        System.out.println("3. Copy Claude's JSON reply and save it in this folder as clips_1.json, clips_2.json, ...");
        System.out.println("   (number matches the part)");
        System.out.println("4. Run this program again to cut the mp4 clips.");
    }


    static List<Path> findClipFiles() throws Exception {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Path.of("."), "clips*.json")) {
            for (Path f : ds) files.add(f);
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    static List<Clip> readClips(List<Path> files) throws Exception {
        List<Clip> out = new ArrayList<>();
        for (Path f : files) {
            String text = Files.readString(f, StandardCharsets.UTF_8);
            int a = text.indexOf('[');
            int b = text.lastIndexOf(']');
            if (a < 0 || b < a) {
                System.out.println("Skipping " + f + ": no JSON array found");
                continue;
            }
            try {
                for (JsonNode c : M.readTree(text.substring(a, b + 1))) {
                    out.add(new Clip(
                            c.get("startIdx").asInt(),
                            c.get("endIdx").asInt(),
                            c.path("title").asText("untitled"),
                            c.path("score").asInt(0),
                            c.path("reason").asText("")));
                }
                System.out.println("Read " + f);
            } catch (Exception e) {
                System.out.println("Skipping " + f + ": invalid JSON (" + e.getMessage() + ")");
            }
        }
        return out;
    }


    static List<Cut> validate(List<Clip> clips, JsonNode segs) {
        List<Cut> cuts = new ArrayList<>();
        for (Clip c : clips) {
            if (c.startIdx() < 0 || c.endIdx() >= segs.size() || c.startIdx() >= c.endIdx()) continue;
            double s = segs.get(c.startIdx()).get("start").asDouble();
            double e = segs.get(c.endIdx()).get("end").asDouble();
            double len = e - s;
            if (len < MIN_SEC || len > MAX_SEC || c.score() < MIN_SCORE) continue;
            cuts.add(new Cut(s, e, c));
        }

        cuts.sort(Comparator.comparingInt((Cut c) -> c.clip().score()).reversed());
        List<Cut> kept = new ArrayList<>();
        for (Cut c : cuts) {
            boolean overlaps = kept.stream().anyMatch(k -> c.start() < k.end() && c.end() > k.start());
            if (!overlaps) kept.add(c);
        }

        kept.sort(Comparator.comparingDouble(Cut::start));
        return kept;
    }


    static void cutClips(Path video, List<Cut> cuts) throws Exception {
        Path outDir = Files.createDirectories(Path.of("clips"));
        int n = 1;
        for (Cut c : cuts) {
            double start = Math.max(0, c.start() - PAD);
            double dur = (c.end() + PAD) - start;
            String name = String.format("clip_%02d.mp4", n++);

            run("ffmpeg", "-y", "-ss", String.valueOf(start), "-i", video.toString(),
                    "-t", String.valueOf(dur),
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "128k",
                    "-movflags", "+faststart",
                    outDir.resolve(name).toString());

            System.out.printf("%s  score=%d  %s  (%s)%n",
                    name, c.clip().score(), c.clip().title(), c.clip().reason());
        }
    }


    static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).inheritIO().start();
        if (p.waitFor() != 0) {
            throw new RuntimeException("Command failed: " + String.join(" ", cmd));
        }
    }

    static void requireEnv(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Environment variable " + name + " is not set");
        }
    }
}