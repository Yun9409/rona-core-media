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

    @Test
    public void recognizesExpandedLibVlcVideoAudioSubtitleAndAttachmentExtensions() throws Exception {
        // Expanded video extensions
        String[] extraVideos = {
            "clip.mts", "clip.m2v", "clip.ts", "clip.tp", "clip.trp", "clip.rmvb", "clip.rm",
            "clip.asf", "clip.divx", "clip.f4v", "clip.vob", "clip.ifo", "clip.3g2", "clip.3gpp",
            "clip.mxf", "clip.dv", "clip.dat", "clip.nsv", "clip.amv", "clip.mp2v", "clip.mpv2", "clip.ogm"
        };
        for (String name : extraVideos) {
            assertTrue("Expected video: " + name, KoraMediaVaultManager.isVideoExtension(name));
            assertTrue("Expected media: " + name, KoraMediaVaultManager.isMediaFile(name));
            assertFalse("Must not be audio: " + name, KoraMediaVaultManager.isAudioExtension(name));
        }

        // Expanded audio extensions
        String[] extraAudios = {
            "track.aif", "track.aifc", "track.m4b", "track.m4p", "track.m4r", "track.mka",
            "track.ape", "track.tta", "track.wv", "track.tak", "track.dsf", "track.dff",
            "track.amr", "track.awb", "track.ac3", "track.eac3", "track.dts", "track.mp2",
            "track.mpa", "track.mp1", "track.spx", "track.caf", "track.mid", "track.midi",
            "track.rmi", "track.mpc", "track.au", "track.snd", "track.ra", "track.voc"
        };
        for (String name : extraAudios) {
            assertTrue("Expected audio: " + name, KoraMediaVaultManager.isAudioExtension(name));
            assertTrue("Expected media: " + name, KoraMediaVaultManager.isMediaFile(name));
            assertFalse("Must not be video: " + name, KoraMediaVaultManager.isVideoExtension(name));
        }

        // Expanded subtitle & translatable extensions
        String[] extraSubs = { "voice.lrc", "voice.sbv", "voice.ttml", "voice.dfxp" };
        for (String name : extraSubs) {
            assertTrue("Expected subtitle: " + name, KoraMediaVaultManager.isSubtitleFile(name));
            assertTrue("Expected translatable: " + name, KoraMediaVaultManager.isTranslatableSubtitleFile(name));
        }
        assertTrue(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("track01.ko.lrc"));
        assertTrue(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("track01.kr.ttml"));
        assertFalse(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("track01.ja.lrc"));

        // Attachment classification & collection
        assertEquals("image", KoraMediaVaultManager.classifyAttachmentKind("cover.heic"));
        assertEquals("image", KoraMediaVaultManager.classifyAttachmentKind("art.avif"));
        assertEquals("image", KoraMediaVaultManager.classifyAttachmentKind("logo.svg"));
        assertEquals("text", KoraMediaVaultManager.classifyAttachmentKind("script.txt"));
        assertEquals("text", KoraMediaVaultManager.classifyAttachmentKind("tracklist.cue"));
        assertEquals("text", KoraMediaVaultManager.classifyAttachmentKind("readme.html"));
        assertEquals("pdf", KoraMediaVaultManager.classifyAttachmentKind("booklet.pdf"));
        assertEquals("archive", KoraMediaVaultManager.classifyAttachmentKind("bonus_pack.zip"));
        assertEquals("other", KoraMediaVaultManager.classifyAttachmentKind("extra.psd"));

        File root = tmp.newFolder("full_pack");
        writeFile(root, "Audio/01.tta", "tta-data");
        writeFile(root, "Audio/01.lrc", "[00:01.00]Hello\n");
        writeFile(root, "Booklet/01_cover.webp", "img");
        writeFile(root, "Booklet/manual.pdf", "pdf");
        writeFile(root, "Scripts/readme.nfo", "info");
        writeFile(root, "Extras/nested_bonus.zip", "zip");
        writeFile(root, "Extras/unknown.bin", "bin");
        writeFile(root, ".rona_media_meta.json", "{}");
        writeFile(root, "__MACOSX/._01_cover.webp", "junk");

        assertEquals(1, KoraMediaVaultManager.collectMediaFilesSorted(root).size());
        assertEquals(1, KoraMediaVaultManager.collectSubtitleFilesSorted(root).size());
        List<File> attachments = KoraMediaVaultManager.collectAttachmentFilesSorted(root);
        assertEquals(5, attachments.size());
    }

    @Test
    public void parsesLrcSbvTtmlAndMatchesLrcToAudioTrack() throws Exception {
        String lrc = "[ti:Track 01]\n"
            + "[offset:500]\n"
            + "[00:02.00][00:10.50]First and chorus line\n"
            + "[00:05.25]Second <00:05.50>line\n"
            + "[00:07.00]\n";
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> lrcCues =
            KoraMediaSubtitleBatchTranslator.parseSubtitleText(lrc, "track01.lrc");
        assertEquals(3, lrcCues.size());
        assertEquals(1500L, lrcCues.get(0).startMs);
        assertEquals(4750L, lrcCues.get(0).endMs);
        assertEquals("First and chorus line", lrcCues.get(0).text);
        assertEquals(4750L, lrcCues.get(1).startMs);
        assertEquals(6500L, lrcCues.get(1).endMs);
        assertEquals("Second line", lrcCues.get(1).text);
        assertEquals(10000L, lrcCues.get(2).startMs);
        assertEquals("First and chorus line", lrcCues.get(2).text);

        String sbv = "0:00:01.500,0:00:04.250\nHello from SBV\nLine two\n\n0:00:05.000,0:00:07.000\nNext cue\n";
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> sbvCues =
            KoraMediaSubtitleBatchTranslator.parseSubtitleText(sbv, "clip.sbv");
        assertEquals(2, sbvCues.size());
        assertEquals(1500L, sbvCues.get(0).startMs);
        assertEquals(4250L, sbvCues.get(0).endMs);
        assertEquals("Hello from SBV\nLine two", sbvCues.get(0).text);

        String ttml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>\n"
            + "<p begin=\"00:00:01.000\" end=\"00:00:03.500\">Hello &amp; welcome<br/>to TTML</p>\n"
            + "<p begin=\"4.5s\" dur=\"2s\">Second &lt;cue&gt;</p>\n"
            + "</div></body></tt>";
        List<KoraMediaSubtitleBatchTranslator.SubtitleCue> ttmlCues =
            KoraMediaSubtitleBatchTranslator.parseSubtitleText(ttml, "clip.ttml");
        assertEquals(2, ttmlCues.size());
        assertEquals(1000L, ttmlCues.get(0).startMs);
        assertEquals(3500L, ttmlCues.get(0).endMs);
        assertEquals("Hello & welcome\nto TTML", ttmlCues.get(0).text);
        assertEquals(4500L, ttmlCues.get(1).startMs);
        assertEquals(6500L, ttmlCues.get(1).endMs);
        assertEquals("Second <cue>", ttmlCues.get(1).text);

        // Verify .lrc matches audio file (.tta) with same stem
        File root = tmp.newFolder("audio_lrc_match");
        File audioFile = writeFile(root, "Voice/01_scene.tta", "audio-bytes");
        File lrcFile = writeFile(root, "Voice/01_scene.lrc", lrc);
        KoraMediaVaultManager.SubtitleMatchPlan plan = KoraMediaVaultManager.matchSubtitles(
            root,
            KoraMediaVaultManager.collectMediaFilesSorted(root),
            KoraMediaVaultManager.collectSubtitleFilesSorted(root)
        );
        List<File> matched = plan.matchedByMediaCanonicalPath.get(audioFile.getCanonicalPath());
        assertNotNull(matched);
        assertEquals(1, matched.size());
        assertEquals(lrcFile.getCanonicalPath(), matched.get(0).getCanonicalPath());
    }

    @Test
    public void preservesSpecialCharactersAndUnicodeNfcNfdPathsAndRecoversCjkTextCharsets() throws Exception {
        // RFC 3986 path segment round-trip: #, ?, %, +, space, [brackets], Hangul/Japanese
        String trickySeg = "[Bonus #1] 100% Track + Ver? (한글 日本語).tta";
        String encoded = KoraMediaVaultManager.encodeUrlPathSegment(trickySeg);
        assertFalse(encoded.contains("#"));
        assertFalse(encoded.contains("?"));
        assertFalse(encoded.contains(" "));
        assertFalse(encoded.contains("["));
        assertFalse(encoded.contains("]"));
        assertEquals(trickySeg, KoraMediaVaultManager.decodeUrlPathSegment(encoded));
        // Literal '+' in raw path segment must NOT be mangled to space
        assertEquals("a+b c", KoraMediaVaultManager.decodeUrlPathSegment("a+b%20c"));

        // Special characters and NFC/NFD fallback resolution inside vault root
        File root = tmp.newFolder("special_chars_pack");
        String folderName = "[CD #1] Track + 100% 보너스";
        String nfcFileName = "한글_가사_[01]+test%20#1.txt";
        File created = writeFile(root, folderName + "/" + nfcFileName, "hello");
        String nfdRel = java.text.Normalizer.normalize(folderName + "/" + nfcFileName, java.text.Normalizer.Form.NFD);
        File resolved = KoraMediaVaultManager.resolveRelativeFileStrictlyInsideDir(root, nfdRel);
        assertNotNull(resolved);
        assertEquals(created.getCanonicalPath(), resolved.getCanonicalPath());

        // Path traversal must be blocked
        assertEquals(null, KoraMediaVaultManager.resolveRelativeFileStrictlyInsideDir(root, "../escape.txt"));

        // CJK charset auto-detection: UTF-8, UTF-16LE, CP949, Shift-JIS
        String krText = "안녕하세요 보이스팩 대본입니다. 오늘도 즐거운 하루 되세요.";
        byte[] cp949Bytes = krText.getBytes(java.nio.charset.Charset.forName("x-windows-949"));
        KoraMediaVaultManager.DecodedTextResult krRes =
            KoraMediaVaultManager.decodeTextBytesWithCharsetInfo(cp949Bytes, "auto");
        assertEquals("CP949", krRes.charset);
        assertEquals(krText, krRes.text);

        String jpText = "こんにちは、これはトラックの台本テキストです。よろしくおねがいします。";
        byte[] sjisBytes = jpText.getBytes(java.nio.charset.Charset.forName("MS932"));
        KoraMediaVaultManager.DecodedTextResult jpRes =
            KoraMediaVaultManager.decodeTextBytesWithCharsetInfo(sjisBytes, "auto");
        assertEquals("Shift-JIS", jpRes.charset);
        assertEquals(jpText, jpRes.text);

        byte[] utf16Bytes = ("\uFEFF" + krText).getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
        KoraMediaVaultManager.DecodedTextResult u16Res =
            KoraMediaVaultManager.decodeTextBytesWithCharsetInfo(utf16Bytes, "auto");
        assertEquals("UTF-16LE", u16Res.charset);
        assertEquals(krText, u16Res.text);
    }

    @Test
    public void normalizesDoubleExtensionSubtitlesAndMatchesAcrossAudioVideoFormats() throws Exception {
        // Double-extension stem normalization with and without language tags in either order
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.wav.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.mp3.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.flac.srt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.mp3.ja.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.wav.ja.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.ja.wav.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.ko.wav.vtt"));
        assertEquals("01", KoraMediaVaultManager.normalizeSubtitleStem("01.mp4.en.forced.vtt"));
        assertEquals("movie.2025", KoraMediaVaultManager.normalizeSubtitleStem("movie.2025.mkv.ko.srt"));
        assertTrue(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("01.wav.ko.vtt"));
        assertTrue(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("01.ko.wav.vtt"));
        assertFalse(KoraMediaVaultManager.isKoreanSubtitleFileNamePublic("01.wav.ja.vtt"));

        // Case 1: 01.wav.vtt <-> 01.wav
        File wavRoot = tmp.newFolder("double_ext_wav");
        File wavTrack = writeFile(wavRoot, "Voice/01.wav", "wav-audio");
        File wavVtt = writeFile(wavRoot, "Voice/01.wav.vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nHello\n");
        KoraMediaVaultManager.SubtitleMatchPlan wavPlan = KoraMediaVaultManager.matchSubtitles(
            wavRoot,
            KoraMediaVaultManager.collectMediaFilesSorted(wavRoot),
            KoraMediaVaultManager.collectSubtitleFilesSorted(wavRoot)
        );
        List<File> wavMatched = wavPlan.matchedByMediaCanonicalPath.get(wavTrack.getCanonicalPath());
        assertNotNull(wavMatched);
        assertEquals(1, wavMatched.size());
        assertEquals(wavVtt.getCanonicalPath(), wavMatched.get(0).getCanonicalPath());
        assertTrue(wavPlan.standaloneSubtitles.isEmpty());

        // Case 2: 01.wav.vtt <-> converted 01.mp3 (and 02.wav.vtt <-> 02.flac, 03.wav.vtt <-> 03.m4a)
        File crossRoot = tmp.newFolder("double_ext_cross_format");
        File mp3Track = writeFile(crossRoot, "MP3/01.mp3", "mp3-audio");
        File mp3CrossVtt = writeFile(crossRoot, "MP3/01.wav.vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nCross\n");
        File flacTrack = writeFile(crossRoot, "FLAC/02.flac", "flac-audio");
        File flacCrossSrt = writeFile(crossRoot, "FLAC/02.wav.srt", "1\n00:00:00,000 --> 00:00:02,000\nCross\n");
        File m4aTrack = writeFile(crossRoot, "M4A/03.m4a", "m4a-audio");
        File m4aCrossVtt = writeFile(crossRoot, "Subtitles/03.ja.wav.vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nCross\n");
        KoraMediaVaultManager.SubtitleMatchPlan crossPlan = KoraMediaVaultManager.matchSubtitles(
            crossRoot,
            KoraMediaVaultManager.collectMediaFilesSorted(crossRoot),
            KoraMediaVaultManager.collectSubtitleFilesSorted(crossRoot)
        );
        List<File> mp3Matched = crossPlan.matchedByMediaCanonicalPath.get(mp3Track.getCanonicalPath());
        assertNotNull(mp3Matched);
        assertEquals(1, mp3Matched.size());
        assertEquals(mp3CrossVtt.getCanonicalPath(), mp3Matched.get(0).getCanonicalPath());

        List<File> flacMatched = crossPlan.matchedByMediaCanonicalPath.get(flacTrack.getCanonicalPath());
        assertNotNull(flacMatched);
        assertEquals(1, flacMatched.size());
        assertEquals(flacCrossSrt.getCanonicalPath(), flacMatched.get(0).getCanonicalPath());

        List<File> m4aMatched = crossPlan.matchedByMediaCanonicalPath.get(m4aTrack.getCanonicalPath());
        assertNotNull(m4aMatched);
        assertEquals(1, m4aMatched.size());
        assertEquals(m4aCrossVtt.getCanonicalPath(), m4aMatched.get(0).getCanonicalPath());
        assertTrue(crossPlan.standaloneSubtitles.isEmpty());

        // Case 3: 01.mp3.ja.vtt <-> 01.mp3
        File langRoot = tmp.newFolder("double_ext_lang");
        File track01 = writeFile(langRoot, "01.mp3", "mp3-audio");
        File subJa = writeFile(langRoot, "01.mp3.ja.vtt", "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nこんにちは\n");
        KoraMediaVaultManager.SubtitleMatchPlan langPlan = KoraMediaVaultManager.matchSubtitles(
            langRoot,
            KoraMediaVaultManager.collectMediaFilesSorted(langRoot),
            KoraMediaVaultManager.collectSubtitleFilesSorted(langRoot)
        );
        List<File> langMatched = langPlan.matchedByMediaCanonicalPath.get(track01.getCanonicalPath());
        assertNotNull(langMatched);
        assertEquals(1, langMatched.size());
        assertEquals(subJa.getCanonicalPath(), langMatched.get(0).getCanonicalPath());
        assertTrue(langPlan.standaloneSubtitles.isEmpty());
    }
}
