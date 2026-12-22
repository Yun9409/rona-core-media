package com.korastudio.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class KoraMediaVaultManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File writeFile(File root, String relPath, String content) throws IOException {
        File target = new File(root, relPath);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return target;
    }

    @Test
    public void collectsMediaAndSubtitlesRecursivelyBeyondDepthEight() throws Exception {
        File root = tmp.newFolder("deep_zip");
        // 12 nested levels deep (previously missed due to depth > 8 cap)
        String deepDir = "a/b/c/d/e/f/g/h/i/j/k/l";
        writeFile(root, "top.mp4", "video-top");
        writeFile(root, deepDir + "/deep_episode.mkv", "video-deep");
        writeFile(root, deepDir + "/deep_episode.ko.srt", "1\n00:00:00,000 --> 00:00:02,000\n안녕하세요\n");
        writeFile(root, "audio/nested/voice.flac", "audio-flac");
        writeFile(root, "subs/orphan_notes.vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n단독 자막\n");
        // macOS metadata and hidden files must be ignored
        writeFile(root, "__MACOSX/top.mp4", "junk");
        writeFile(root, ".hidden/secret.mp4", "junk");

        List<File> media = KoraMediaVaultManager.collectMediaFilesSorted(root);
        List<File> subs = KoraMediaVaultManager.collectSubtitleFilesSorted(root);

        assertEquals(3, media.size());
        assertEquals(2, subs.size());
        assertTrue(media.stream().anyMatch(f -> f.getName().equals("deep_episode.mkv")));
        assertTrue(subs.stream().anyMatch(f -> f.getName().equals("deep_episode.ko.srt")));
        assertTrue(subs.stream().anyMatch(f -> f.getName().equals("orphan_notes.vtt")));
    }

    @Test
    public void matchesSubtitlesBySameFolderCrossFolderAndPreservesDuplicatesAndStandalone() throws Exception {
        File root = tmp.newFolder("nested_pack");

        // Duplicate filenames in separate subfolders must never overwrite or cross-bind
        File part1Vid = writeFile(root, "Season1/Part1/01.mp4", "vid-p1");
        File part1Sub = writeFile(root, "Season1/Part1/Subs/01.ko.srt", "p1-sub");
        File part2Vid = writeFile(root, "Season1/Part2/01.mp4", "vid-p2");
        File part2Sub = writeFile(root, "Season1/Part2/Subs/01.srt", "p2-sub");

        // Same-folder exact + language-tagged subtitles
        File ep2Vid = writeFile(root, "Videos/episode_02.mkv", "vid-ep2");
        File ep2SubKo = writeFile(root, "Videos/episode_02.ko.srt", "ep2-ko");
        File ep2SubEn = writeFile(root, "Videos/episode_02.en.vtt", "ep2-en");

        // Cross-folder match (Videos/ vs Subtitles/)
        File ep3Vid = writeFile(root, "Videos/episode_03.mp4", "vid-ep3");
        File ep3Sub = writeFile(root, "Subtitles/episode_03.ass", "ep3-ass");

        // Standalone subtitle with no matching media file
        File standaloneSub = writeFile(root, "Extras/director_commentary.smi", "standalone");

        List<File> media = KoraMediaVaultManager.collectMediaFilesSorted(root);
        List<File> subs = KoraMediaVaultManager.collectSubtitleFilesSorted(root);
        assertEquals(4, media.size());
        assertEquals(6, subs.size());

        KoraMediaVaultManager.SubtitleMatchPlan plan =
            KoraMediaVaultManager.matchSubtitles(root, media, subs);

        // Verify Part1/01.mp4 bound ONLY to Part1/Subs/01.ko.srt
        List<File> p1Matches = plan.matchedByMediaCanonicalPath.get(part1Vid.getCanonicalPath());
        assertNotNull(p1Matches);
        assertEquals(1, p1Matches.size());
        assertEquals(part1Sub.getCanonicalPath(), p1Matches.get(0).getCanonicalPath());

        // Verify Part2/01.mp4 bound ONLY to Part2/Subs/01.srt
        List<File> p2Matches = plan.matchedByMediaCanonicalPath.get(part2Vid.getCanonicalPath());
        assertNotNull(p2Matches);
        assertEquals(1, p2Matches.size());
        assertEquals(part2Sub.getCanonicalPath(), p2Matches.get(0).getCanonicalPath());

        // Verify episode_02 matched both .ko.srt (prioritized first) and .en.vtt
        List<File> ep2Matches = plan.matchedByMediaCanonicalPath.get(ep2Vid.getCanonicalPath());
        assertNotNull(ep2Matches);
        assertEquals(2, ep2Matches.size());
        assertEquals(ep2SubKo.getCanonicalPath(), ep2Matches.get(0).getCanonicalPath());
        assertEquals(ep2SubEn.getCanonicalPath(), ep2Matches.get(1).getCanonicalPath());

        // Verify episode_03 matched cross-folder Subtitles/episode_03.ass
        List<File> ep3Matches = plan.matchedByMediaCanonicalPath.get(ep3Vid.getCanonicalPath());
        assertNotNull(ep3Matches);
        assertEquals(1, ep3Matches.size());
        assertEquals(ep3Sub.getCanonicalPath(), ep3Matches.get(0).getCanonicalPath());

        // Verify standalone subtitle is preserved
        assertEquals(5, plan.matchedSubtitleCount);
        assertEquals(1, plan.standaloneSubtitles.size());
        assertEquals(standaloneSub.getCanonicalPath(), plan.standaloneSubtitles.get(0).getCanonicalPath());

        // Verify language stem normalization helper
        assertEquals("episode_02", KoraMediaVaultManager.normalizeSubtitleStem("episode_02.ko.srt"));
        assertEquals("movie.2025", KoraMediaVaultManager.normalizeSubtitleStem("movie.2025.en.forced.vtt"));
        assertFalse(KoraMediaVaultManager.isMediaFile("director_commentary.smi"));
        assertTrue(KoraMediaVaultManager.isSubtitleFile("director_commentary.smi"));
    }

    @Test
    public void stripsRedundantSingleTopLevelWrapperFolderOnly() {
        List<String> wrapped = java.util.Arrays.asList(
            "MyPack/Season1/01.mp4",
            "MyPack/Season2/01.mp4",
            "MyPack/Bonus/02.mp4"
        );
        String wrapper = KoraMediaVaultManager.computeCommonWrapperFolder(wrapped);
        assertEquals("MyPack", wrapper);
        assertEquals("Season1", KoraMediaVaultManager.stripWrapperFolder("MyPack/Season1", wrapper));
        assertEquals("", KoraMediaVaultManager.stripWrapperFolder("MyPack", wrapper));

        List<String> multiRoot = java.util.Arrays.asList(
            "Season1/01.mp4",
            "Season2/01.mp4"
        );
        assertEquals("", KoraMediaVaultManager.computeCommonWrapperFolder(multiRoot));
    }

    @Test
    public void parsesSrtVttAssAndTranslatesInChunksWithBinarySplitFallback() throws Exception {
        String vtt = "WEBVTT\n\n00:00:01.200 --> 00:00:03.500 align:center\nHello world\n\n00:00:04.000 --> 00:00:06.000\nSecond line\n";
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> vttCues =
            KoraMediaSubtitleBatchTranslator.parseSubtitleText(vtt, "ep01.vtt");
        assertEquals(2, vttCues.size());
        assertEquals(1200L, vttCues.get(0).startMs);
        assertEquals("Hello world", vttCues.get(0).text);
        assertFalse(KoraMediaSubtitleBatchTranslator.isLikelyKoreanCues(vttCues));

        String ass = "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            + "Dialogue: 0,0:00:05.50,0:00:08.00,Default,,0,0,0,,{\\i1}Good morning\\Nfriend\n";
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> assCues =
            KoraMediaSubtitleBatchTranslator.parseSubtitleText(ass, "ep01.ass");
        assertEquals(1, assCues.size());
        assertEquals(5500L, assCues.get(0).startMs);
        assertEquals("Good morning\nfriend", assCues.get(0).text);

        // Test chunk translation with forced parse failure on 4-cue batch -> safe binary split fallback
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> batchCues = java.util.Arrays.asList(
            new KoraMediaSubtitleBatchTranslator.SubtitleCue(0, 1000, "Line one"),
            new KoraMediaSubtitleBatchTranslator.SubtitleCue(1000, 2000, "이미 한국어 자막입니다"),
            new KoraMediaSubtitleBatchTranslator.SubtitleCue(2000, 3000, "Line three"),
            new KoraMediaSubtitleBatchTranslator.SubtitleCue(3000, 4000, "Line four"),
            new KoraMediaSubtitleBatchTranslator.SubtitleCue(4000, 5000, "Line five")
        );
        java.util.concurrent.atomic.AtomicInteger callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> translated =
            KoraMediaSubtitleBatchTranslator.translateCuesInChunks(
                batchCues,
                4,
                500,
                (sys, user, maxTok) -> {
                    int n = callCount.incrementAndGet();
                    if (n == 1) {
                        // Malformed response for 4-line chunk triggers binary split into 2+2
                        return "unnumbered broken response";
                    }
                    StringBuilder sb = new StringBuilder();
                    String[] ls = user.split("\n");
                    for (int i = 0; i < ls.length; i++) {
                        sb.append("[").append(i + 1).append("] 번역:").append(ls[i].replaceFirst("^\\[\\d+\\]\\s*", "")).append("\n");
                    }
                    return sb.toString();
                },
                new java.util.concurrent.atomic.AtomicBoolean(false),
                0,
                null
            );

        assertEquals(5, translated.size());
        assertEquals("번역:Line one", translated.get(0).text);
        assertEquals("이미 한국어 자막입니다", translated.get(1).text);
        assertEquals("번역:Line three", translated.get(2).text);
        assertEquals("번역:Line four", translated.get(3).text);
        assertEquals("번역:Line five", translated.get(4).text);
        assertTrue(KoraMediaSubtitleBatchTranslator.isLikelyKoreanCues(translated));
        assertTrue(KoraMediaSubtitleBatchTranslator.buildStandardSrtContent(translated).contains("00:00:02,000 --> 00:00:03,000"));
    }
}
