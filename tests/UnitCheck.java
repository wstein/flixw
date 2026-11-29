// flixw unit checks -- the parts of stage 0 the shell suite cannot reach from outside.
//
//   javac -d <out> src/stage0/flixw.java src/assets/flixw-cli.java src/assets/flixw-jdk.java \
//         src/assets/flixw-examples.java src/assets/flixw-local.java tests/UnitCheck.java
//   java -cp <out> UnitCheck tests/corpus
//
// Compiled and run by tests/run.sh; not a separate CI entry point. The groups, in the
// order they appear below:
//
//   1, 2. the manifest scanner over a corpus of real published flix.toml files, compared
//         against what python3's tomllib -- a conforming parser -- read from each of them,
//         and the pin rewrite as a property over that same corpus: it changes one line
//      3. hand-written adversarial manifests, which the real corpus does not contain
//      4. the bounds on runCapture, which end to end would cost a 30-second test case
//   5, 6. JDK selection and provisioning, none of which may touch the network
//      7. pin targets: which release URL a repository and version resolve to
//      8. verb capture against both help renderers, which needs no JAR once the parsing
//         is separated from the subprocess that produces the text
//      9. the lock schema: that the published JSON Schema and the hand-written validators
//         reach the same verdict on the same values
//
// Groups 1 and 2 are the corpus test docs/LIMITATIONS.md calls for: the scanner is
// hand-written and fails closed, so the question worth answering is whether it disagrees
// with a real parser on manifests people actually publish.
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public final class UnitCheck {

    static int pass;
    static int fail;

    static void ok() { pass++; }

    static void bad(String label, String detail) {
        fail++;
        System.out.println("  FAIL " + label);
        System.out.println("       " + detail);
    }

    static void eq(String label, String want, String got) {
        if (want == null ? got == null : want.equals(got)) ok();
        else bad(label, "want " + q(want) + ", got " + q(got));
    }

    static String q(String s) { return s == null ? "(absent)" : "'" + s + "'"; }

    /**
     * One field of an option row, or a marker when the option is missing entirely.
     *
     * <p>Indexing the array directly reads better and fails worse: a parser that drops
     * an option -- the exact regression these cases exist for -- then throws NPE out of
     * main, which names no assertion and abandons every check after it.
     */
    static String field(java.util.Map<String, String[]> rows, String key, int i) {
        String[] r = rows.get(key);
        return r == null ? "(no such option)" : r[i];
    }

    /** Multi-line fixtures without escape soup; every case below is written a line at a time. */
    static String lines(String... l) { return String.join("\n", l) + "\n"; }

    // ---- 1 and 2: the real corpus -----------------------------------------

    record Row(String slug, String kind, String value) {}

    static List<Row> rows(Path dir) throws IOException {
        List<Row> out = new ArrayList<>();
        for (String row : Files.readAllLines(dir.resolve("expected.tsv"), StandardCharsets.UTF_8)) {
            if (row.isBlank() || row.startsWith("#")) continue;
            String[] f = row.split("\t", -1);
            out.add(new Row(f[0], f[1], f.length > 2 ? f[2] : ""));
        }
        return out;
    }

    static void corpus(Path dir, List<Row> rows) throws IOException {
        for (Row r : rows) {
            String label = "corpus " + r.slug();
            String text = Files.readString(dir.resolve(r.slug() + ".toml"), StandardCharsets.UTF_8);
            try {
                String got = flixw.tomlLookup(text, "package", "flix", r.slug());
                switch (r.kind()) {
                    case "OK" -> eq(label, r.value(), got);
                    case "NONE" -> eq(label, null, got);
                    default -> bad(label, "expected a rejection for a non-string value, got " + q(got));
                }
            } catch (flixw.Fail e) {
                if (r.kind().equals("NONSTRING")) ok();
                else bad(label, "rejected a manifest tomllib accepts: " + e.getMessage());
            }
        }
        System.out.println("  ok   corpus: " + rows.size() + " real manifests agree with tomllib");
    }

    // ---- 3: adversarial manifests the wild does not supply -----------------

    /** want == null: the key must be absent. want starting with '!': the read must fail. */
    record Case(String name, String toml, String want) {}

    static final String TQ = new String(new char[] { '"', '"', '"' });
    static final String TA = new String(new char[] { '\'', '\'', '\'' });

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        c.add(new Case("decoy in another table",
            lines("[package]", "flix = \"1.0.0\"", "", "[other]", "flix = \"9.9.9\""), "1.0.0"));
        c.add(new Case("decoy inside a basic multi-line string",
            lines("[package]", "description = " + TQ, "flix = \"9.9.9\"", TQ, "flix = \"1.0.0\""),
            "1.0.0"));
        c.add(new Case("decoy inside a literal multi-line string",
            lines("[package]", "description = " + TA, "flix = \"9.9.9\"", TA, "flix = \"1.0.0\""),
            "1.0.0"));
        c.add(new Case("multi-line string closing on the same line",
            lines("[package]", "description = " + TQ + "one line" + TQ, "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("dotted key at the root",
            lines("package.flix = \"1.0.0\""), "1.0.0"));
        // Every spelling below is the same key to a real TOML parser. Matching the raw
        // text saw only the first, so a manifest could state a floor flixw did not read
        // and an older compiler ran with nothing reported.
        c.add(new Case("dotted key with spaces around the dot",
            lines("package . flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("dotted key with a quoted last segment",
            lines("package.\"flix\" = \"1.0.0\""), "1.0.0"));
        c.add(new Case("dotted key with a quoted first segment",
            lines("\"package\".flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("dotted key inside the table it names",
            lines("[package]", "a.b = \"x\"", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("a dot inside a quoted key is not a separator",
            lines("[package]", "\"a.flix\" = \"9.9.9\"", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("quoted key that spells the dotted form is not it",
            lines("\"package.flix\" = \"9.9.9\""), null));
        c.add(new Case("empty key segment", lines("package..flix = \"1.0.0\""), "!"));

        // Everything below was checked against python3 -m tomllib first: the expectation
        // is the oracle's answer, not this scanner's. The array cases are why the scanner
        // now tracks bracket depth -- an authors entry holding `flix = "9.9.9"` read as an
        // assignment, and one with an unbalanced quote in it made a legal manifest
        // unreadable, which is worse than misreading it.
        c.add(new Case("inline table holding the key",
            lines("[package]", "deps = { flix = \"9.9.9\" }", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("nested inline table",
            lines("[package]", "x = { a = { flix = \"9.9.9\" } }", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("array spanning lines",
            lines("[package]", "authors = [", "  \"a\",", "  \"b\",", "]", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("array element that looks like an assignment",
            lines("[package]", "authors = [", "  \"flix = \\\"9.9.9\\\"\",", "]", "flix = \"1.0.0\""),
            "1.0.0"));
        c.add(new Case("bracket inside a string is not depth",
            lines("[package]", "authors = [\"a]b\"]", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("array of tables before the package",
            lines("[[bin]]", "name = \"x\"", "", "[package]", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("comment on the table header line",
            lines("[package] # the package", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("equals inside a value",
            lines("[package]", "name = \"a=b\"", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("hash inside a literal string",
            lines("[package]", "name = 'a#b'", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("a quoted decoy in the trailing comment",
            lines("[package]", "flix = \"1.0.0\" # \"9.9.9\""), "1.0.0"));
        c.add(new Case("unterminated quoted key", lines("\"package.flix = \"1.0.0\""), "!"));
        // A dotted key is relative to the table it sits under, so this one is
        // [package.package].flix -- not a second [package].flix. tomllib agrees.
        c.add(new Case("a dotted key under [package] nests, it does not duplicate",
            lines("[package]", "flix = \"1.0.0\"", "", "package.flix = \"9.9.9\""), "1.0.0"));
        c.add(new Case("quoted table header",
            lines("[\"package\"]", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("trailing comment",
            lines("[package]", "flix = \"1.0.0\"  # pinned"), "1.0.0"));
        c.add(new Case("hash inside a quoted value earlier in the table",
            lines("[package]", "name = \"a#b\"", "flix = \"1.0.0\""), "1.0.0"));
        c.add(new Case("single-quoted value",
            lines("[package]", "flix = '1.0.0'"), "1.0.0"));
        c.add(new Case("array of tables does not leak into [package]",
            lines("[package]", "name = \"x\"", "[[dep]]", "flix = \"9.9.9\""), null));
        c.add(new Case("a table whose name merely starts with package",
            lines("[packages]", "flix = \"9.9.9\""), null));
        c.add(new Case("no flix key at all",
            lines("[package]", "name = \"x\""), null));
        c.add(new Case("duplicate [package] table",
            lines("[package]", "flix = \"1.0.0\"", "[package]", "name = \"x\""), "!"));
        c.add(new Case("duplicate flix key",
            lines("[package]", "flix = \"1.0.0\"", "flix = \"2.0.0\""), "!"));
        c.add(new Case("unquoted value",
            lines("[package]", "flix = 1.0.0"), "!"));
        c.add(new Case("multi-line value for flix itself",
            lines("[package]", "flix = " + TQ, "1.0.0", TQ), "!"));
        c.add(new Case("unterminated table header",
            lines("[package", "flix = \"1.0.0\""), "!"));
        return c;
    }

    static void adversarial() {
        for (Case c : cases()) {
            String label = "adversarial: " + c.name();
            boolean mustFail = "!".equals(c.want());
            String got;
            try {
                got = flixw.tomlLookup(c.toml(), "package", "flix", c.name());
            } catch (flixw.Fail e) {
                if (mustFail) ok();
                else bad(label, "unexpected rejection: " + e.getMessage());
                continue;
            }
            if (mustFail) { bad(label, "expected a rejection, got " + q(got)); continue; }
            eq(label, c.want(), got);
        }
        System.out.println("  ok   adversarial: " + cases().size() + " hand-written manifests");
    }

    // ---- 4: the capture bounds --------------------------------------------

    static void bounded() throws IOException {
        Path javaExe = flixw.exeIn(System.getProperty("java.home"));
        Path tmp = Files.createTempDirectory("flixw-unit-");
        try {
            // A child that starts and then says nothing. Before the fix the deadline was
            // tested around a blocking read(), so this call did not return at all.
            Path silent = tmp.resolve("Silent.java");
            Files.writeString(silent, lines(
                "public final class Silent {",
                "    public static void main(String[] a) throws Exception { Thread.sleep(600_000); }",
                "}"));
            long t0 = System.nanoTime();
            String out = flixw.runCapture(List.of(javaExe.toString(), silent.toString()),
                                         Duration.ofSeconds(2), 1 << 16);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (out != null) bad("bounded capture: silent child", "want null, got " + out.length() + " chars");
            else if (ms > 60_000) bad("bounded capture: silent child", "returned only after " + ms + "ms");
            else ok();

            // And a child that will not stop talking must not be allowed to fill the heap.
            Path chatty = tmp.resolve("Chatty.java");
            Files.writeString(chatty, lines(
                "public final class Chatty {",
                "    public static void main(String[] a) {",
                "        for (int i = 0; i < 500000; i++) System.out.println(\"noise noise noise\");",
                "    }",
                "}"));
            String capped = flixw.runCapture(List.of(javaExe.toString(), chatty.toString()),
                                            Duration.ofSeconds(120), 4096);
            if (capped == null) bad("bounded capture: chatty child", "timed out instead of truncating");
            else if (capped.length() > 4096) bad("bounded capture: chatty child",
                                                 capped.length() + " chars for a 4096-byte cap");
            else ok();

            // The ordinary case still has to work.
            String version = flixw.runCapture(List.of(javaExe.toString(), "--version"),
                                             Duration.ofSeconds(60), 1 << 16);
            if (version == null || version.isBlank())
                bad("bounded capture: ordinary child", "captured nothing from java --version");
            else ok();
            System.out.println("  ok   bounded capture: silent, chatty and ordinary children");
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    // ---- 5: choosing among discovered JDKs --------------------------------

    /**
     * The scenario is a developer machine with several JDKs and none of them exported:
     * the search finds them all and something has to pick. It cannot be staged in CI --
     * a runner has one JDK -- so it is asserted here, on the pure function.
     */
    static java.util.List<flixw.Jvm> jdks(int... features) {
        java.util.List<flixw.Jvm> out = new ArrayList<>();
        for (int f : features) out.add(new flixw.Jvm(Paths.get("/jdk" + f), f, "known installation"));
        return out;
    }

    static void chooser() {
        // Everything here is expressed relative to the ceiling rather than against the
        // number it happens to hold: these are statements about the *rule*, and raising
        // TESTED_CEILING after testing a new JDK should not look like a broken chooser.
        int top = flixw.TESTED_CEILING;

        // The case measured on a real machine: several JDKs installed, one of them above
        // the ceiling, and the old first-in-directory-order rule answered that one --
        // because a symlink named `java` sorts before `openjdk@21`.
        flixw.Jvm pick = flixw.chooseInstall(jdks(top + 1, 11, 21, 17, top), false);
        eq("chooser: newest inside the tested interval", "" + top,
           pick == null ? null : "" + pick.feature());

        // Above the ceiling is a fallback, not a preference, and the closest one wins.
        pick = flixw.chooseInstall(jdks(top + 2, top + 1, top + 5), false);
        eq("chooser: lowest above the ceiling when nothing fits", "" + (top + 1),
           pick == null ? null : "" + pick.feature());

        // FLIXW_STRICT_JAVA removes that fallback entirely.
        pick = flixw.chooseInstall(jdks(top + 2, top + 1, top + 5), true);
        eq("chooser: strict refuses everything above the ceiling", null,
           pick == null ? null : "" + pick.feature());

        // Below the floor is never a candidate, strict or not.
        pick = flixw.chooseInstall(jdks(8, 11, 17, 20), false);
        eq("chooser: below the floor is never chosen", null,
           pick == null ? null : "" + pick.feature());

        pick = flixw.chooseInstall(jdks(), false);
        eq("chooser: nothing found is not a choice", null,
           pick == null ? null : "" + pick.feature());

        // Exactly at the boundaries, both of which are inclusive.
        pick = flixw.chooseInstall(jdks(flixw.MIN_JAVA), false);
        eq("chooser: the floor itself is usable", "" + flixw.MIN_JAVA,
           pick == null ? null : "" + pick.feature());
        pick = flixw.chooseInstall(jdks(top, 21), true);
        eq("chooser: the ceiling itself is usable under strict", "" + top,
           pick == null ? null : "" + pick.feature());

        System.out.println("  ok   chooser: 7 selections over discovered JDK sets");
    }

    // ---- 6: JDK provisioning, everything that must not touch the network ---

    /**
     * The install itself is a 200MB download and is verified by hand, not here. What is
     * asserted is the part that decides *what* to fetch and whether to trust the answer:
     * every value below arrives as JSON from a third party.
     */
    static void provisioning() {
        // These parse Adoptium's reply, which now lives in src/assets/flixw-jdk.java -- stage 0
        // no longer provisions. findJavaUnder below is still stage 0's: it *discovers* a
        // JDK the asset installed earlier, on every run, without fetching the asset.
        //
        // Shaped like a real Adoptium reply, which describes the .pkg installer *before*
        // the archive and gives both a checksum and a link. Reading the first match in
        // the document fetches the installer and verifies it against its own digest --
        // consistently, and uselessly. This is the case that catches that.
        String body = "[{\"binary\":{\"installer\":{"
                    + "\"name\":\"OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12_8.pkg\","
                    + "\"link\":\"https://github.com/adoptium/x.pkg\","
                    + "\"checksum\":\"" + "b".repeat(64) + "\"},"
                    + "\"package\":{"
                    + "\"name\":\"OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12_8.tar.gz\","
                    + "\"link\":\"https://github.com/adoptium/x.tar.gz\","
                    + "\"checksum\":\"" + "a".repeat(64) + "\"}}}]";

        eq("metadata: the installer is not the package",
           "OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12_8.pkg", flixwjdk.jsonField(body, "name"));
        String pkg = flixwjdk.jsonObject(body, "package");
        eq("metadata: package name", "OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12_8.tar.gz",
           flixwjdk.jsonField(pkg, "name"));
        eq("metadata: package checksum, not the installer's", "a".repeat(64),
           flixwjdk.jsonField(pkg, "checksum"));
        eq("metadata: package link", "https://github.com/adoptium/x.tar.gz",
           flixwjdk.jsonField(pkg, "link"));
        eq("metadata: an absent field is absent", null, flixwjdk.jsonField(pkg, "nope"));
        // The key is quoted into the pattern, so a key containing regex metacharacters
        // must not become one.
        eq("metadata: a key is not a pattern", null, flixwjdk.jsonField(pkg, "na.e"));
        eq("metadata: an absent object is absent", null, flixwjdk.jsonObject(body, "nope"));

        // Nested braces have to balance, or the object ends at the first inner close.
        eq("metadata: nested objects balance", "x",
           flixwjdk.jsonField(flixwjdk.jsonObject("{\"a\":{\"b\":{\"c\":1},\"d\":\"x\"}}", "a"), "d"));

        // Windows is published as a zip and nothing else; the rest as tar.gz.
        eq("coords: archive type follows the platform",
           System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                 .startsWith("windows") ? "zip" : "tar.gz",
           flixwjdk.jdkArchiveType());
        String arch = flixwjdk.jdkArch();
        if (arch != null && !arch.equals("aarch64") && !arch.equals("x64"))
            bad("coords: architecture", "unexpected " + arch);
        else ok();

        // The Windows archive is a zip built on a Unix machine: entries carry mode 0770
        // and java.util.zip discards it, so everything lands 0644. Requiring an executable
        // bit there would find no java.exe at all. Both trees are built here because CI
        // never runs the install itself.
        try {
            Path root = Files.createTempDirectory("flixw-jdk-");
            try {
                Path bin = root.resolve("jdk-21.0.12+8").resolve("bin");
                Files.createDirectories(bin);
                String want = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                                    .startsWith("windows") ? "java.exe" : "java";
                Path exe = bin.resolve(want);
                Files.writeString(exe, "not really a jvm");
                // 0644, exactly as unzip leaves it.
                Path found = flixw.findJavaUnder(root);
                if (want.equals("java.exe")) {
                    eq("findJavaUnder: a zip-extracted java.exe is found", exe.toString(),
                       found == null ? null : found.toString());
                } else {
                    eq("findJavaUnder: a non-executable java is not a JDK", null,
                       found == null ? null : found.toString());
                    exe.toFile().setExecutable(true, true);
                    eq("findJavaUnder: an executable one is", exe.toString(),
                       flixw.findJavaUnder(root) == null ? null : flixw.findJavaUnder(root).toString());
                }
                eq("findJavaUnder: nothing under an empty tree", null,
                   flixw.findJavaUnder(Files.createTempDirectory("flixw-empty-")) == null
                       ? null : "something");
            } finally {
                try (var w = Files.walk(root)) {
                    w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                        try { Files.deleteIfExists(x); } catch (IOException ignored) { }
                    });
                }
            }
        } catch (IOException e) { bad("findJavaUnder", e.toString()); }

        System.out.println("  ok   provisioning: metadata parsing and platform coordinates");
    }

    // ---- 13: which release `--upgrade` offers -----------------------------

    /**
     * `wrapper --upgrade` must not offer a pre-release, and the whole of that policy is one
     * URL.
     *
     * <p>Every 0.x flixw is published as a GitHub pre-release, and GitHub's `releases/latest`
     * excludes those -- so an adopter running `--upgrade` is never moved onto one, and asks for
     * a pre-release by tag through `FLIXW_RELEASE_SOURCE` instead. That is a deliberate product
     * decision explained at length in {@code latestBase}'s own comment, and until now nothing
     * checked it: changing this URL to any other spelling of "newest" would have started
     * shipping pre-releases to everyone with a green suite.
     *
     * <p>The override branch is not asserted here, because `env` reads the real environment and
     * a test cannot set one for its own JVM. tests/run.sh covers it end to end instead, which is
     * the better test anyway -- it upgrades an actual project through an actual fixture release.
     */
    static void releaseChannel() {
        String base = flixw.latestBase();
        eq("upgrade: the default release source is GitHub's latest",
           "https://github.com/wstein/flixw/releases/latest/download/", base);
        // Named separately from the equality above: if someone rewrites that URL, this is the
        // assertion whose failure says *why* it mattered.
        if (base.contains("/releases/latest/")) ok();
        else bad("upgrade: the default must be `releases/latest`, which skips pre-releases",
                 "got " + base);
        if (base.endsWith("/")) ok();
        else bad("upgrade: the base must end in a slash, since asset names are appended to it",
                 "got " + base);
    }

    // ---- 13: the asset set a release publishes ----------------------------

    /**
     * Which release `wrapper --upgrade` reaches for.
     *
     * <p>`latest` skips pre-releases and is whatever GitHub says today; a named version
     * is a fixed URL. FLIXW_RELEASE_SOURCE outranks both, because it already names one
     * release -- a mirror, or a staging directory -- so appending a version to it would
     * ask for a release inside a release.
     */
    static void upgradeTarget() {
        eq("upgrade: no version means latest", "true",
           String.valueOf(flixw.releaseBase(null).endsWith("/releases/latest/download/")));
        eq("upgrade: a version names its own release",
           "https://github.com/wstein/flixw/releases/download/v0.25.8/",
           flixw.releaseBase("0.25.8"));
        // Both spellings of one release resolve the same way, since `strip` runs first.
        eq("upgrade: latest and a version differ", "false",
           String.valueOf(flixw.releaseBase(null).equals(flixw.releaseBase("0.25.8"))));
    }

    /**
     * `--upgrade --pre-release` reaches a release {@code /releases/latest} cannot see --
     * one still finishing `verify` in release.yaml, or a real pre-release version -- by
     * asking the releases API for the newest entry instead of the filtered shortcut.
     *
     * <p>The live request itself is not asserted here for the same reason {@link
     * #releaseChannel} does not assert one: a test cannot make the JVM see a fake network
     * response. What is asserted is the pure half -- pulling {@code tag_name} out of a
     * response body -- and the URL that request is made against, which is what a rename of
     * either would actually break.
     */
    static void prereleaseChannel() {
        eq("pre-release: the endpoint is the releases API, not the latest shortcut", "true",
           String.valueOf(flixw.RELEASES_API.startsWith(
               "https://api.github.com/repos/wstein/flixw/releases")));
        // Newest-first by creation date is the API's own contract, not flixw's -- so the
        // one thing worth pinning here is that only one object is asked for.
        eq("pre-release: only the newest entry is requested", "true",
           String.valueOf(flixw.RELEASES_API.contains("per_page=1")));
        // A real response carries dozens of fields before tag_name; the extractor must not
        // require any particular one to come first.
        String body = "[{\"url\":\"https://api.github.com/repos/wstein/flixw/releases/1\","
                    + "\"id\":1,\"prerelease\":true,\"tag_name\":\"v0.31.0-rc.1\","
                    + "\"name\":\"flixw 0.31.0-rc.1\"}]";
        eq("pre-release: tag_name is pulled out of a real response shape",
           "v0.31.0-rc.1", flixw.extractTagName(body));
        eq("pre-release: no tag_name at all yields no target", null,
           flixw.extractTagName("[{\"id\":1}]"));
        eq("pre-release: an empty or broken body yields no target", null,
           flixw.extractTagName(""));
    }

    /**
     * Rewriting a release asset URL for a newer tag, which is how upgrade finds one.
     *
     * <p>Derived from the URL the lock already records rather than from a naming scheme:
     * that URL worked once, and between two releases of one project only the tag moves.
     * Anything not a github release asset has to be declined rather than guessed at.
     */
    static void upgradeUrls() {
        String gh = "https://github.com/o/r/releases/download/v1.2.3/plugin.jar";
        eq("upgrade: a github asset is recognised", "true",
           String.valueOf(flixw.GH_ASSET.matcher(gh).matches()));
        eq("upgrade: a file url is not", "false",
           String.valueOf(flixw.GH_ASSET.matcher("file:///tmp/p.jar").matches()));
        // A tag names one release whichever way it is spelled; the lock records the
        // version, so the two have to compare equal or every run looks like an upgrade.
        eq("upgrade: v-prefix is not a different version", "1.2.3", flixw.strip("v1.2.3"));
        eq("upgrade: a bare version survives", "1.2.3", flixw.strip("1.2.3"));
        eq("upgrade: no source, nothing to derive", null, flixw.newerAsset(null, "1.0.0"));
        eq("upgrade: a non-github source is declined", null,
           flixw.newerAsset("https://example.invalid/p.jar", "1.0.0"));
    }

    /**
     * Declared verbs: the shape rule, and what sanitising a manifest value means.
     *
     * <p>A manifest attribute is third-party text headed for a terminal and for a
     * committed file, so an escape character in one is a terminal control sequence in
     * every help screen that renders it. Stripped rather than escaped: nothing
     * legitimate in a one-line description needs one.
     */
    static void declaredVerbs() {
        String esc = String.valueOf((char) 27);
        eq("verb: control characters do not survive", "a [31m b",
           flixw.sanitize("a " + esc + "[31m\tb", 100));
        eq("verb: length is bounded", "8",
           String.valueOf(flixw.sanitize("abcdefghijklmnop", 8).length()));
        eq("verb: null is not a value", "", flixw.sanitize(null, 10));
        // The owner lookup dispatch uses: a lock is the only place a claim is recorded.
        flixw.Lock l = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64),
            "flix/flix", null, null, java.util.Map.of("m",
                new flixw.PluginDep("1.0.0", "b".repeat(64), null, "", "metrics")));
        eq("verb: the lock names the owner", "m", flixw.commandOwner(l, "metrics"));
        eq("verb: an unclaimed word has none", null, flixw.commandOwner(l, "nosuch"));

        // isUpstream gates run's auto-- and help's option curation: both must apply only
        // to a verified, unoverridden flix/flix pin, never to a fork or a FLIX_JAR override
        // -- format(help) alone cannot tell a fork reusing scopt's layout from the real
        // thing, so this is the actual provenance check both features rely on.
        flixw.Lock explicit = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64),
            "flix/flix", null, null, java.util.Map.of());
        flixw.Lock defaultRepo = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64),
            null, null, null, java.util.Map.of());
        flixw.Lock fork = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64),
            "wstein/flix-fork", null, null, java.util.Map.of());
        if (flixw.isUpstream(explicit, false) && flixw.isUpstream(defaultRepo, false)
            && !flixw.isUpstream(explicit, true)
            && !flixw.isUpstream(fork, false)
            && !flixw.isUpstream(null, false)) ok();
        else bad("isUpstream", "explicit=" + flixw.isUpstream(explicit, false)
                             + " overridden=" + flixw.isUpstream(explicit, true)
                             + " fork=" + flixw.isUpstream(fork, false));
        // What the renderer is told: only a stock lock with no override is upstream.
        eq("help context: stock lock", "true", upstreamLine(explicit, false));
        eq("help context: default repository", "true", upstreamLine(defaultRepo, false));
        eq("help context: fork lock", "false", upstreamLine(fork, false));
        eq("help context: stock lock with an override", "false", upstreamLine(explicit, true));
    }

    static String upstreamLine(flixw.Lock lock, boolean override) {
        for (String l : flixw.helpContext(null, lock, null, null, null, null, override, null).split("\n"))
            if (l.startsWith("upstream=")) return l.substring(9);
        return "missing";
    }

    /**
     * A plugin's declared description, through the lock reader and writer.
     *
     * <p>It is the one free-text value in the format -- every other is pattern-checked into a
     * shape that cannot contain a quote or a backslash -- so the round trip is what says the
     * escaping is right rather than merely present.
     */
    static void pluginDescription() {
        String lock = flixw.lockText("0.25.5", "flix/flix", "0.75.3", "https://x/flix.jar",
            "a".repeat(64), "0.75.3", null,
            java.util.Map.of("demo", new flixw.PluginDep("1.0.0", "b".repeat(64),
                                                         "https://x/p.jar", "does a thing", "")));
        eq("plugin desc: written into the lock", "true",
           String.valueOf(lock.contains("description = \"does a thing\"")));
        // A plugin that declares nothing gains no empty key to explain.
        String bare = flixw.lockText("0.25.5", "flix/flix", "0.75.3", "https://x/flix.jar",
            "a".repeat(64), "0.75.3", null,
            java.util.Map.of("demo", new flixw.PluginDep("1.0.0", "b".repeat(64), null, "", "")));
        eq("plugin desc: absent when undeclared", "false",
           String.valueOf(bare.contains("description")));
        // The two escapes a TOML basic string needs, on the only value that can carry them.
        eq("plugin desc: a quote is escaped", "a \\\"b\\\"", flixw.tomlEscape("a \"b\""));
        eq("plugin desc: a backslash is escaped", "a\\\\b", flixw.tomlEscape("a\\b"));
    }

    /**
     * {@code loadSpec} reads a picocli-spec DSL for one curated compiler version -- exact
     * command/option/positional fidelity, for the versions a spec has been authored for.
     * An untraced version must fall back rather than guess.
     */
    static void curatedSpecs() {
        eq("specs: no curated spec for an untraced version", "true",
           String.valueOf(flixwcli.loadSpec("0.99.0").isEmpty()));
        var spec060 = flixwcli.loadSpec("0.60.0");
        eq("specs: 0.60.0 is curated", "true", String.valueOf(spec060.isPresent()));
        eq("specs: 0.60.0 has check", "true",
           String.valueOf(spec060.get().subcommands().containsKey("check")));

        var spec067 = flixwcli.loadSpec("0.67.0");
        eq("specs: 0.67.0 is curated", "true", String.valueOf(spec067.isPresent()));
        eq("specs: 0.67.0 has clean", "true",
           String.valueOf(spec067.get().subcommands().containsKey("clean")));

        var spec0761 = flixwcli.loadSpec("0.76.1");
        eq("specs: 0.76.1 is curated via range resolution", "true", String.valueOf(spec0761.isPresent()));
        eq("specs: 0.76.1 has run", "true",
           String.valueOf(spec0761.get().subcommands().containsKey("run")));

        // SPECS is what specFileForVersion resolves against, and flixw-specs.jar is built from
        // the directory: a spec in one and not the other ships unreachable, or is reached and
        // missing -- silently either way, since both degrade to the compiler's own --help.
        var onDisk = new java.util.TreeSet<String>();
        try (var ds = Files.newDirectoryStream(Path.of(System.getProperty("flixw.specs.dir")), "flix-*.picocli")) {
            for (Path f : ds) onDisk.add(f.getFileName().toString());
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        eq("specs: SPECS names exactly the curated files", onDisk.toString(),
           new java.util.TreeSet<>(flixwcli.SPECS).toString());

        var spec = flixwcli.loadSpec("0.76.2");
        eq("specs: 0.76.2 is curated", "true", String.valueOf(spec.isPresent()));
        var check = spec.get().subcommands().get("check");
        eq("specs: check is a subcommand of the curated spec", "true",
           String.valueOf(check != null));
        eq("specs: check keeps its own positional", "1",
           String.valueOf(check.getCommandSpec().positionalParameters().size()));
        var install = spec.get().subcommands().get("install");
        eq("specs: install's package argument is required", "true",
           String.valueOf(install.getCommandSpec().positionalParameters().get(0).required()));

        // 0.77.0 made the three package commands variadic, and gave upgrade and the two
        // effect commands an optional package -- read from its Main.scala, not assumed to
        // be 0.76.2's shape, which is what a missing spec would silently have rendered.
        var spec077 = flixwcli.loadSpec("0.77.0");
        eq("specs: 0.77.0 is curated", "true", String.valueOf(spec077.isPresent()));
        var sub077 = spec077.get().subcommands();
        eq("specs: 0.77.0 install takes one or more packages", "1..*",
           sub077.get("install").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.77.0 remove takes one or more packages", "1..*",
           sub077.get("remove").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.77.0 upgrade takes any number of packages", "0..*",
           sub077.get("upgrade").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.77.0 eff-check takes an optional package", "0..1",
           sub077.get("eff-check").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.77.0 eff-lock takes an optional package", "0..1",
           sub077.get("eff-lock").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.77.0 --pause-on-exit is a root option", "true",
           String.valueOf(spec077.get().findOption("--pause-on-exit") != null));
        // Bootstrap.clean(cwd) no longer resolves dependencies, so neither option reaches it.
        eq("specs: 0.77.0 clean takes no dependency options", "true",
           String.valueOf(sub077.get("clean").getCommandSpec().findOption("--github-token") == null));
        // 0.78.0 changed no command; 0.79.0 reworded the effect commands' package argument.
        // Both stay optional, and 0.78.0 shares 0.77.0's spec rather than a copy of it.
        var spec078 = flixwcli.loadSpec("0.78.0");
        eq("specs: 0.78.0 is served", "true", String.valueOf(spec078.isPresent()));
        var spec079 = flixwcli.loadSpec("0.79.0");
        eq("specs: 0.79.0 is curated", "true", String.valueOf(spec079.isPresent()));
        var sub079 = spec079.get().subcommands();
        eq("specs: 0.79.0 keeps the 0.77.0 command set", sub077.keySet().toString(),
           sub079.keySet().toString());
        eq("specs: 0.79.0 eff-check package stays optional", "0..1",
           sub079.get("eff-check").getCommandSpec().positionalParameters().get(0).arity().toString());
        eq("specs: 0.79.0 retains Xsubeffecting", "true",
           String.valueOf(sub079.get("check").getCommandSpec().findOption("--Xsubeffecting") != null));
        eq("specs: 0.79.0 retains benchmark flags", "true",
           String.valueOf(spec079.get().findOption("--Xbenchmark-code-size") != null));
        eq("specs: 0.79.0 has no Xsve", "true",
           String.valueOf(sub079.get("check").getCommandSpec().findOption("--Xsve") == null));
        var spec080 = flixwcli.loadSpec("0.80.0");
        eq("specs: 0.80.0 is curated", "true", String.valueOf(spec080.isPresent()));
        if (spec080.isPresent()) {
            var check080 = spec080.get().subcommands().get("check").getCommandSpec();
            eq("specs: 0.80.0 exposes Xsve", "true", String.valueOf(check080.findOption("--Xsve") != null));
            var rootSve080 = spec080.get().findOption("--Xsve");
            var checkSve080 = check080.findOption("--Xsve");
            eq("specs: 0.80.0 root exposes Xsve", "true", String.valueOf(rootSve080 != null));
            if (rootSve080 != null) {
                eq("specs: 0.80.0 root Xsve takes one value", "1", rootSve080.arity().toString());
                eq("specs: 0.80.0 root Xsve takes a String", "java.lang.String", rootSve080.type().getName());
            }
            if (checkSve080 != null) {
                eq("specs: 0.80.0 check Xsve takes one value", "1", checkSve080.arity().toString());
                eq("specs: 0.80.0 check Xsve takes a String", "java.lang.String", checkSve080.type().getName());
            }
            eq("specs: 0.80.0 removes Xsubeffecting", "true", String.valueOf(check080.findOption("--Xsubeffecting") == null));
            for (String flag : java.util.List.of("--Xbenchmark-code-size", "--Xbenchmark-incremental",
                    "--Xbenchmark-phases", "--Xbenchmark-frontend", "--Xbenchmark-throughput")) {
                eq("specs: 0.80.0 removes " + flag, "true", String.valueOf(spec080.get().findOption(flag) == null));
            }
        }
        // 0.81.0's stock --help differs from 0.80.0 only in the version header.
        // Without the alias, help silently becomes the full raw screen and completion
        // loses the compiler options even though the upstream CLI has not changed.
        eq("specs: 0.81.0 reuses the verified 0.80.0 spec", "flix-0.80.0.picocli",
           flixwcli.specFileForVersion("0.81.0"));
        var spec081 = flixwcli.loadSpec("0.81.0");
        eq("specs: 0.81.0 is served", "true", String.valueOf(spec081.isPresent()));
        if (spec081.isPresent()) {
            var ctx081 = new flixwcli.Ctx();
            ctx081.kv.put("upstream", "true");
            ctx081.kv.put("compilerVersion", "0.81.0");
            ctx081.kv.put("compilerVerbs", "check");
            ctx081.sections.put("owners", java.util.Collections.singletonList(new String[]{"check", "compiler"}));
            var tree081 = flixwcli.tree(ctx081, "./flixw");
            var check081 = tree081.subcommands().get("check").getCommandSpec();
            eq("specs: 0.81.0 help keeps the check synopsis", "1",
               String.valueOf(check081.positionalParameters().size()));
            eq("specs: 0.81.0 completion keeps check's value-taking Xsve", "1",
               check081.findOption("--Xsve").arity().toString());
            eq("specs: 0.81.0 completion keeps root Xsve", "true",
               String.valueOf(tree081.findOption("--Xsve") != null));
        }
        // BUILTIN_VERBS is what completion offers when no compiler's help could be read, so it
        // must name every command of the newest curated release -- the spec is the one place
        // that already had to be updated by hand when upstream moved.
        var missing = new java.util.TreeSet<>(sub077.keySet());
        missing.removeAll(flixw.BUILTIN_VERBS);
        eq("specs: BUILTIN_VERBS names every 0.77.0 command", "[]", missing.toString());

        eq("ansi: NO_COLOR suppresses color", "OFF", flixwcli.ansi("1").name());
        eq("ansi: empty NO_COLOR suppresses color", "OFF", flixwcli.ansi("").name());
        // Not Ansi.AUTO: this process has no console attached (it is run from a build
        // script, same as CI), so System.console() == null and color stays off -- the
        // fix for picocli's Ansi.AUTO mistaking Git Bash on Windows for a color terminal.
        eq("ansi: absent NO_COLOR defers to System.console(), off here", "OFF",
           flixwcli.ansi(null).name());

        var exSpec = flixwcli.examplesSpec(null);
        eq("examplesSpec: has list", "true", String.valueOf(exSpec.subcommands().containsKey("list")));
        eq("examplesSpec: has run", "true", String.valueOf(exSpec.subcommands().containsKey("run")));
        eq("examplesSpec: run has <name> positional", "<name>",
           exSpec.subcommands().get("run").getCommandSpec().positionalParameters().get(0).paramLabel());
        eq("examplesSpec: has local", "true", String.valueOf(exSpec.subcommands().containsKey("local")));
        // The verbs flixw-examples.java relays and the ones help lists are two copies in two
        // files; this is what keeps them one list. stat (0.76.0) and the package commands
        // (0.76.2) were missing from both for as long as neither was checked against the other.
        var helpVerbs = new java.util.TreeSet<>(exSpec.subcommands().keySet());
        helpVerbs.removeAll(List.of("list", "local"));
        eq("examples: help lists exactly the verbs the asset relays",
           new java.util.TreeSet<>(flixwexamples.VERBS).toString(), helpVerbs.toString());
        eq("examples: relays stat and the package commands", "true",
           String.valueOf(flixwexamples.VERBS.containsAll(List.of("stat", "install", "remove", "upgrade"))));

        var locSpec = flixwcli.localSpec(null);
        eq("localSpec: has add", "true", String.valueOf(locSpec.subcommands().containsKey("add")));
        eq("localSpec: has list", "true", String.valueOf(locSpec.subcommands().containsKey("list")));
        eq("localSpec: has remove", "true", String.valueOf(locSpec.subcommands().containsKey("remove")));
        eq("localSpec: has status", "true", String.valueOf(locSpec.subcommands().containsKey("status")));
        eq("localSpec: has run", "true", String.valueOf(locSpec.subcommands().containsKey("run")));
        eq("localSpec: add has <path> positional", "<path>",
           locSpec.subcommands().get("add").getCommandSpec().positionalParameters().get(0).paramLabel());
        eq("localSpec: remove has <coordinate> positional", "<coordinate>",
           locSpec.subcommands().get("remove").getCommandSpec().positionalParameters().get(0).paramLabel());

        var exLocSpec = flixwcli.localSpec("./flixw examples local", false);
        eq("examplesLocalSpec: does not have add", "false", String.valueOf(exLocSpec.subcommands().containsKey("add")));
        eq("examplesLocalSpec: has run", "true", String.valueOf(exLocSpec.subcommands().containsKey("run")));

        List<String> overlayInSpec = new ArrayList<>();
        for (String sub : locSpec.subcommands().keySet()) {
            if (!List.of("add", "list", "remove", "status").contains(sub)) overlayInSpec.add(sub);
        }
        eq("localSpec: overlay subcommands match flixwlocal.OVERLAY_VERBS",
           flixwlocal.OVERLAY_VERBS.toString(), overlayInSpec.toString());
    }

    static int runHelpCapture(String[] args, StringBuilder outCapture) throws Exception {
        java.io.PrintStream realOut = System.out, realErr = System.err;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream sink = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
        System.setOut(sink);
        java.io.ByteArrayOutputStream errSink = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(errSink, true, StandardCharsets.UTF_8));
        try {
            return flixwcli.run(args);
        } finally {
            System.setOut(realOut);
            System.setErr(realErr);
            if (outCapture != null) outCapture.append(out.toString(StandardCharsets.UTF_8));
        }
    }

    /** Exit status, stdout and stderr of one renderer run. */
    record Ran(int rc, String out, String err) { }

    static Ran runCaptured(String... args) throws Exception {
        java.io.PrintStream realOut = System.out, realErr = System.err;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new java.io.PrintStream(err, true, StandardCharsets.UTF_8));
        int rc;
        // An exception out of the renderer is a failed assertion, not the end of the run: the
        // status -1 matches no expectation and the type and message land in stderr for the report.
        try { rc = flixwcli.run(args); }
        catch (Throwable t) { rc = -1; System.err.println("threw " + t); }
        finally { System.setOut(realOut); System.setErr(realErr); }
        return new Ran(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /**
     * Stage 0's request to the inspector, produced by the real {@code inspectContext} and read
     * by the real {@code flixwinspect.read}: values with a backslash, a line break, a tab, an
     * {@code =} or a trailing {@code :} must come back as they went in, for the one key
     * ({@code cacheRoot}) and the one table ({@code systemJdks}) that carry filesystem paths.
     */
    static void inspectContract() throws Exception {
        List<String> names = new ArrayList<>();
        for (String n : new String[]{"plain", "back\\slash", "line\nbreak", "tab\there", "carriage\rreturn",
                                     "eq=sign", "trailing:", "\\n literal", "a\\\nb"}) {
            try { Paths.get("/uc-inspect/" + n); names.add(n); }
            catch (java.nio.file.InvalidPathException e) { /* this platform cannot name it */ }
        }
        Path ctxFile = Files.createTempFile("uc-inspect-", ".txt");
        Path jdks = Files.createTempDirectory("uc-inspect-jdks-");
        for (String n : names) {
            Path root = Paths.get("/uc-inspect/" + n);
            // A JDK that exists, so the version comes from its release file and nothing is run.
            Path exe = jdks.resolve(n).resolve("bin").resolve("java");
            Files.createDirectories(exe.getParent());
            Files.writeString(exe, "");
            Files.writeString(exe.getParent().getParent().resolve("release"), "JAVA_VERSION=\"21.0.1\"\n");
            String text = flixw.inspectContext(null, null, root, List.of(exe));
            Files.writeString(ctxFile, text, StandardCharsets.UTF_8);
            flixwinspect.Ctx c = flixwinspect.read(ctxFile);
            String label = "inspect context: " + q(n) + " ";
            eq(label + "cacheRoot", root.toString(), c.cacheRoot);
            eq(label + "systemJdks rows", "1", String.valueOf(c.systemJdks.size()));
            if (c.systemJdks.size() == 1) {
                eq(label + "systemJdks columns", "3", String.valueOf(c.systemJdks.get(0).length));
                eq(label + "systemJdks version", "21.0.1", c.systemJdks.get(0)[0]);
                eq(label + "systemJdks path", exe.toString(), c.systemJdks.get(0)[1]);
            }
        }
        // The version field: stage 0 states the layout it wrote, and the reader refuses one it
        // does not know rather than reading it as the layout it does.
        String text = flixw.inspectContext(null, null, Paths.get("/uc-inspect/x"), List.of());
        eq("inspect context: first line is the version", "contract=1", text.split("\n", 2)[0]);
        for (String bad : new String[]{"2", "-1", "x", "", " 1"}) {
            Files.writeString(ctxFile, "contract=" + bad + "\ncacheRoot=/x\n", StandardCharsets.UTF_8);
            Ran r = runInspect(ctxFile);
            eq("inspect context: contract=" + q(bad) + " refused", "87", String.valueOf(r.rc()));
            eq("inspect context: contract=" + q(bad) + " says why", "true",
               String.valueOf(r.err().contains("context contract")));
            eq("inspect context: contract=" + q(bad) + " prints nothing on stdout", "", r.out());
        }
        // The layouts it does know are read, not refused: nothing on stderr, status 0.
        Files.writeString(ctxFile, text, StandardCharsets.UTF_8);
        Ran good = runInspect(ctxFile);
        eq("inspect context: contract=1 is read", "0", String.valueOf(good.rc()));
        eq("inspect context: contract=1 is silent on stderr", "", good.err());
        Files.writeString(ctxFile, "cacheRoot=/uc-inspect/x\n", StandardCharsets.UTF_8);
        Ran none = runInspect(ctxFile);
        eq("inspect context: contract absent is read", "0", String.valueOf(none.rc()));
        eq("inspect context: contract absent is silent on stderr", "", none.err());
        // A negative number is reported as itself, not as a non-number.
        Files.writeString(ctxFile, "contract=-1\n", StandardCharsets.UTF_8);
        eq("inspect context: contract=-1 is named", "true",
           String.valueOf(runInspect(ctxFile).err().contains("contract -1;")));
        Files.writeString(ctxFile, "contract=x\n", StandardCharsets.UTF_8);
        eq("inspect context: contract=x is named", "true",
           String.valueOf(runInspect(ctxFile).err().contains("contract x;")));
        // The two tables that systemJdks is not: lockPlugins through the real producer, with a
        // plugin whose name and version hold the awkward characters; cachedJdks through the
        // reader, because the producer lists the machine's own cache.
        String awk = "a\\b\tc\nd=e:";
        flixw.Lock plugged = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64), "flix/flix", null, null,
            java.util.Map.of(awk, new flixw.PluginDep("1.0\t" + awk, "b".repeat(64), null, null, null)));
        Files.writeString(ctxFile, flixw.inspectContext(plugged, null, Paths.get("/uc-inspect/x"), List.of()),
                          StandardCharsets.UTF_8);
        flixwinspect.Ctx pc = flixwinspect.read(ctxFile);
        eq("inspect context: lockPlugins name round trip", awk, pc.lockPlugins.keySet().iterator().next());
        eq("inspect context: lockPlugins version round trip", "1.0\t" + awk + "-" + "b".repeat(64),
           pc.lockPlugins.values().iterator().next());
        Files.writeString(ctxFile, "contract=1\n\ncachedJdks:\n21.0.1\\t\\\\x\td\\nir\tdefault\n", StandardCharsets.UTF_8);
        flixwinspect.Ctx cc = flixwinspect.read(ctxFile);
        eq("inspect context: cachedJdks version unescaped", "21.0.1\t\\x", cc.cachedJdks.get(0)[0]);
        eq("inspect context: cachedJdks name unescaped", "d\nir", cc.cachedJdks.get(0)[1]);
        eq("inspect context: cachedJdks columns", "3", String.valueOf(cc.cachedJdks.get(0).length));
        // A row that ends in a colon is a row, not a table head.
        Files.writeString(ctxFile, "contract=1\n\nsystemJdks:\n21.0.1\t/p:\n21.0.2\t/q\n", StandardCharsets.UTF_8);
        flixwinspect.Ctx colon = flixwinspect.read(ctxFile);
        eq("inspect context: a row ending in a colon stays a row", "2", String.valueOf(colon.systemJdks.size()));
        // A stage 0 from before the field wrote raw values; this reader still reads them raw.
        Files.writeString(ctxFile, "cacheRoot=C:\\cache\\flixw\nwrapperVersion=1.0.0\n\nsystemJdks:\n"
            + "21.0.1\tC:\\jdk\\bin\\java.exe\t\n", StandardCharsets.UTF_8);
        flixwinspect.Ctx old = flixwinspect.read(ctxFile);
        eq("inspect context: contract absent reads raw cacheRoot", "C:\\cache\\flixw", old.cacheRoot);
        eq("inspect context: contract absent reads raw path", "C:\\jdk\\bin\\java.exe", old.systemJdks.get(0)[1]);
    }

    static Ran runInspect(Path ctx) throws Exception {
        java.io.PrintStream realOut = System.out, realErr = System.err;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new java.io.PrintStream(err, true, StandardCharsets.UTF_8));
        int rc;
        try { rc = flixwinspect.run(new String[]{ctx.toString()}); }
        catch (Throwable t) { rc = -1; System.err.println("threw " + t); }
        finally { System.setOut(realOut); System.setErr(realErr); }
        return new Ran(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /**
     * A missing curated spec, a broken one and a composition collision are three different
     * situations. Absent is the ordinary case and degrades without a word; broken and colliding
     * are defects in what was shipped, and are said out loud: a completion script is refused
     * (a script generated from half a model is installed into a shell and found out later), while
     * interactive help keeps working from the compiler's own help and warns on stderr.
     *
     * <p>Only files are written and no path is built from a control character, so every
     * platform runs the same cases; paths are compared by file name, not by separator.
     */
    static void specErrors() throws Exception {
        Path helpFile = Files.createTempFile("uc-spec-help-", ".txt");
        Files.writeString(helpFile, "Usage: flix [check|build|run]\nCommand: check\nCommand: build\nCommand: run\n");
        String prev = System.getProperty("flixw.specs.dir");
        try {
            Path none = Files.createTempDirectory("uc-spec-none-");
            Path dup = Files.createTempDirectory("uc-spec-dup-");
            Files.writeString(dup.resolve("flix-0.76.2.picocli"),
                "command flix \"The Flix 0.76.2\" {\n  option --dup : boolean \"x\"\n  option --dup : boolean \"y\"\n"
              + "  command check \"checks.\" {}\n}\n");
            Path junk = Files.createTempDirectory("uc-spec-junk-");
            Files.writeString(junk.resolve("flix-0.76.2.picocli"), "this is not a spec {{{\n");

            for (String version : new String[]{"0.76.2", "0.99.0"}) {
                Path ctx = Files.createTempDirectory("uc-spec-ctx-").resolve("ctx.txt");
                Files.writeString(ctx, "flixwVersion=0.34.9\ncompilerVersion=" + version + "\nupstream=true\n"
                    + "helpFile=" + helpFile + "\ncompilerVerbs=check build run\n"
                    + "wrapperVerbs=pin info doctor validate help task\n\nplugins:\n\ntasks:\n");
                Object[][] cases = {
                    {"absent (empty directory)", none, false},
                    {"duplicate option", dup, true},
                    {"unparsable", junk, true},
                };
                for (Object[] k : cases) {
                    String label = "specs: " + version + " " + k[0] + ": ";
                    // 0.99.0 has no curated spec at all, so no directory can make it broken.
                    boolean broken = (Boolean) k[2] && version.equals("0.76.2");
                    System.setProperty("flixw.specs.dir", k[1].toString());
                    Ran comp = runCaptured(ctx.toString(), "completion", "bash");
                    Ran help = runCaptured(ctx.toString());
                    Ran verb = runCaptured(ctx.toString(), "flix", "check");
                    if (!broken) {
                        eq(label + "completion succeeds", "0", String.valueOf(comp.rc));
                        eq(label + "completion offers the compiler's verbs", "true",
                           String.valueOf(comp.out.contains("check") && comp.out.contains("build")));
                        eq(label + "completion says nothing on stderr", "", comp.err);
                        eq(label + "help succeeds", "0", String.valueOf(help.rc));
                        eq(label + "help says nothing on stderr", "", help.err);
                        eq(label + "help <verb> says nothing on stderr", "", verb.err);
                        continue;
                    }
                    for (String shell : new String[]{"bash", "zsh", "fish", "pwsh"}) {
                        Ran r = runCaptured(ctx.toString(), "completion", shell);
                        eq(label + shell + " completion is refused", "89", String.valueOf(r.rc));
                        eq(label + shell + " completion writes no script", "", r.out);
                        eq(label + shell + " completion names the spec file", "true",
                           String.valueOf(r.err.contains("flix-0.76.2.picocli")));
                        eq(label + shell + " completion names the compiler version", "true",
                           String.valueOf(r.err.contains("0.76.2")));
                    }
                    if (k[1] == dup)
                        eq(label + "completion carries the parser's own reason", "true",
                           String.valueOf(comp.err.contains("--dup")));
                    eq(label + "help still succeeds", "0", String.valueOf(help.rc));
                    eq(label + "help still shows the compiler's verbs", "true",
                       String.valueOf(help.out.contains("check") && help.out.contains("build")));
                    eq(label + "help warns about the spec file", "true",
                       String.valueOf(help.err.contains("flix-0.76.2.picocli") && help.err.contains("warning")));
                    eq(label + "help warns once", "1", String.valueOf(help.err.split("warning", -1).length - 1));
                    eq(label + "help <verb> falls back to the raw help", "true",
                       String.valueOf(verb.rc == 0 && verb.out.contains("Command: check")));
                    eq(label + "help <verb> warns about the spec file", "true",
                       String.valueOf(verb.err.contains("flix-0.76.2.picocli") && verb.err.contains("warning")));
                }
            }
        } finally {
            if (prev == null) System.clearProperty("flixw.specs.dir"); else System.setProperty("flixw.specs.dir", prev);
        }

        // Composition: the root's own definition wins, the clash is reported, the result does
        // not depend on anything but the order the spec declares its options.
        var curated = flixwcli.loadSpec("0.76.2").orElseThrow();
        var seeded = picocli.CommandLine.Model.CommandSpec.create().name("./flixw");
        seeded.addOption(picocli.CommandLine.Model.OptionSpec.builder("--json").description("kept").build());
        List<String> clashes = flixwcli.compose(seeded, curated);
        eq("compose: a name already on the root is reported", "true",
           String.valueOf(clashes.size() == 1 && clashes.get(0).contains("--json")
                          && clashes.get(0).contains("is already defined; the existing one is kept")));
        eq("compose: the root's own option is kept", "kept",
           String.join("", seeded.findOption("--json").description()));
        eq("compose: the rest of the spec still arrives", "true",
           String.valueOf(seeded.findOption("--listen") != null && !seeded.argGroups().isEmpty()));
        // The failure policy around it: tree() cannot reach a clash with shipped specs, so drive it here.
        flixwcli.Ctx cc = flixwcli.Ctx.read(specCtx("0.76.2"));
        var strictRoot = picocli.CommandLine.Model.CommandSpec.create().name("./flixw");
        strictRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--json").description("kept").build());
        try { flixwcli.composeChecked(cc, strictRoot, curated, true); bad("compose: a clash fails a strict build", "no exception"); }
        catch (flixwcli.SpecError e) {
            eq("compose: a clash fails a strict build", "true",
               String.valueOf(e.getMessage().contains("collides") && e.getMessage().contains("--json")));
        }
        var lenientRoot = picocli.CommandLine.Model.CommandSpec.create().name("./flixw");
        lenientRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--json").description("kept").build());
        java.io.PrintStream realErr = System.err;
        java.io.ByteArrayOutputStream warned = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(warned, true, StandardCharsets.UTF_8));
        try { flixwcli.composeChecked(cc, lenientRoot, curated, false); }
        finally { System.setErr(realErr); }
        eq("compose: a clash only warns outside a strict build", "true",
           String.valueOf(warned.toString(StandardCharsets.UTF_8).contains("warning")
                          && warned.toString(StandardCharsets.UTF_8).contains("collides")));
        var again = picocli.CommandLine.Model.CommandSpec.create().name("./flixw");
        again.addOption(picocli.CommandLine.Model.OptionSpec.builder("--json").description("kept").build());
        eq("compose: same inputs, same report", clashes.toString(), flixwcli.compose(again, curated).toString());
        for (String f : flixwcli.SPECS) {
            String v = f.substring("flix-".length(), f.length() - ".picocli".length());
            var fresh = picocli.CommandLine.Model.CommandSpec.create().name("./flixw");
            eq("compose: shipped spec " + v + " collides with nothing", "[]",
               flixwcli.compose(fresh, flixwcli.loadSpec(v).orElseThrow()).toString());
        }
    }

    /** A context file for a project on Flix {@code version} whose compiler lists check, build and run. */
    static Path specCtx(String version) throws IOException {
        Path helpFile = Files.createTempFile("uc-spec-help-", ".txt");
        Files.writeString(helpFile, "Usage: flix [check|build|run]\nCommand: check\nCommand: build\nCommand: run\n");
        Path ctx = Files.createTempDirectory("uc-spec-ctx-").resolve("ctx.txt");
        Files.writeString(ctx, "flixwVersion=0.34.9\ncompilerVersion=" + version + "\nupstream=true\n"
            + "helpFile=" + helpFile + "\ncompilerVerbs=check build run\n"
            + "wrapperVerbs=pin info doctor validate help task\n\nplugins:\n\ntasks:\n");
        return ctx;
    }

    /** Runs {@code body} with {@code -Dflixw.specs.dir} set to {@code dir}, then puts the old value back. */
    static void withSpecsDir(Path dir, Check body) throws Exception {
        String prev = System.getProperty("flixw.specs.dir");
        System.setProperty("flixw.specs.dir", dir.toString());
        try { body.run(); }
        finally { if (prev == null) System.clearProperty("flixw.specs.dir"); else System.setProperty("flixw.specs.dir", prev); }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }

    static <T> T withoutDir(java.util.concurrent.Callable<T> body) throws Exception {
        String prev = System.getProperty("flixw.specs.dir");
        System.clearProperty("flixw.specs.dir");
        try { return body.call(); }
        finally { if (prev != null) System.setProperty("flixw.specs.dir", prev); }
    }

    /** One spec file that is there and cannot be used is broken on every route, whatever way it is unusable. */
    static void specClassification() throws Exception {
        Path ctx = specCtx("0.76.2");
        // Bytes that are not UTF-8: decoding must refuse them rather than substitute U+FFFD.
        Path badBytes = Files.createTempDirectory("uc-spec-bytes-");
        Files.write(badBytes.resolve("flix-0.76.2.picocli"), new byte[]{'c', 'o', 'm', (byte) 0xC3, (byte) 0x28});
        // A directory where the file belongs.
        Path asDir = Files.createTempDirectory("uc-spec-asdir-");
        Files.createDirectory(asDir.resolve("flix-0.76.2.picocli"));
        Object[][] broken = {{"invalid UTF-8", badBytes}, {"a directory in place of the file", asDir}};
        for (Object[] k : broken) {
            withSpecsDir((Path) k[1], () -> {
                Ran r = runCaptured(ctx.toString(), "completion", "bash");
                eq("spec: " + k[0] + " refuses completion", "89", String.valueOf(r.rc));
                eq("spec: " + k[0] + " writes no script", "", r.out);
            });
        }
        // The class-path route, through the seam: the same bytes must be refused there too.
        byte[] bytes = {'c', 'o', 'm', (byte) 0xC3, (byte) 0x28};
        try { flixwcli.loadSpec("0.76.2", n -> new java.io.ByteArrayInputStream(bytes)); bad("spec: invalid UTF-8 from the jar is refused", "loaded"); }
        catch (flixwcli.SpecError e) { eq("spec: invalid UTF-8 from the jar is refused", "true",
            String.valueOf(e.getMessage().contains("flixw-specs.jar") && e.getMessage().contains("MalformedInputException"))); }
        try { flixwcli.loadSpec("0.76.2", n -> new java.io.InputStream() {
                  public int read() throws IOException { throw new IOException("boom"); } });
              bad("spec: an unreadable jar entry is refused", "loaded"); }
        catch (flixwcli.SpecError e) { eq("spec: an unreadable jar entry is refused", "true",
            String.valueOf(e.getMessage().contains("IOException: boom"))); }
        eq("spec: no entry in the jar and no directory is absent", "true",
           String.valueOf(withoutDir(() -> flixwcli.loadSpec("0.76.2", n -> null)).isEmpty()));
        if (!isWindows()) {
            // A link whose target is gone: the file is named, so it is present and unreadable.
            Path dangling = Files.createTempDirectory("uc-spec-dangling-");
            try {
                Files.createSymbolicLink(dangling.resolve("flix-0.76.2.picocli"), dangling.resolve("nowhere"));
                withSpecsDir(dangling, () -> eq("spec: a dangling link refuses completion", "89",
                    String.valueOf(runCaptured(ctx.toString(), "completion", "bash").rc)));
            } catch (UnsupportedOperationException | IOException e) {
                // the file system has no symbolic links; nothing to classify
            }
        }
    }

    /** The reason names the exception type, because for I/O failures the message alone is a path or a byte count. */
    static void specReasons() throws Exception {
        Path ctx = specCtx("0.76.2");
        Path badBytes = Files.createTempDirectory("uc-spec-bytes-");
        Files.write(badBytes.resolve("flix-0.76.2.picocli"), new byte[]{'c', 'o', 'm', (byte) 0xC3, (byte) 0x28});
        withSpecsDir(badBytes, () -> eq("spec reason: invalid UTF-8 names its type", "true",
            String.valueOf(runCaptured(ctx.toString(), "completion", "bash").err.contains("MalformedInputException"))));
        if (!isWindows()) {
            Path locked = Files.createTempDirectory("uc-spec-locked-");
            Path f = locked.resolve("flix-0.76.2.picocli");
            Files.writeString(f, "command flix \"x\" {}\n");
            f.toFile().setReadable(false, false);
            try {
                // Root reads it anyway; the case only exists where the permission is enforced.
                if (!Files.isReadable(f))
                    withSpecsDir(locked, () -> {
                        Ran r = runCaptured(ctx.toString(), "completion", "bash");
                        eq("spec reason: an unreadable file refuses completion", "89", String.valueOf(r.rc));
                        eq("spec reason: an unreadable file names its type", "true",
                           String.valueOf(r.err.contains("AccessDeniedException")));
                    });
            } finally { f.toFile().setReadable(true, false); }
        }
    }

    /** A broken spec is a defect in the release, so the message says how to get a corrected one. */
    static void specRepair() throws Exception {
        Path junk = Files.createTempDirectory("uc-spec-junk-");
        Files.writeString(junk.resolve("flix-0.76.2.picocli"), "this is not a spec {{{\n");
        Path ctx = specCtx("0.76.2");
        withSpecsDir(junk, () -> {
            eq("spec repair: completion names the command", "true", String.valueOf(
                runCaptured(ctx.toString(), "completion", "bash").err.contains("run: ./flixw wrapper --upgrade   (once a newer release carries a corrected spec)")));
            eq("spec repair: help names the command", "true", String.valueOf(
                runCaptured(ctx.toString()).err.contains("run: ./flixw wrapper --upgrade   (once a newer release carries a corrected spec)")));
        });
    }

    /**
     * The group each word is listed under on the overview, keyed by word; a plugin's long form
     * ({@code plugin <name>}) is keyed as written. The screen is rendered from a context that
     * {@code helpContext} produced, so what stage 0 sends is what the renderer shows.
     */
    static java.util.Map<String, String> displayedOwners(String ctxText) throws Exception {
        Path f = Files.createTempDirectory("uc-owner-").resolve("ctx.txt");
        Files.writeString(f, ctxText, StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        runHelpCapture(new String[]{f.toString()}, out);
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        String group = null;
        for (String l : out.toString().split("\n")) {
            if (l.matches("(Compiler|Wrapper|Plugin|Task) commands:")) {
                group = l.substring(0, l.indexOf(' ')).toLowerCase(java.util.Locale.ROOT);
            } else if (l.isBlank() || !l.startsWith("  ") || l.startsWith("  ./flixw")) {
                if (!l.startsWith("  ")) group = group != null && l.isBlank() ? null : group;
            } else if (group != null) {
                String w = l.strip().split("\\s{2,}")[0];
                m.put(w + (m.containsKey(w) ? "#2" : ""), group);
            }
        }
        return m;
    }

    /**
     * Collision fixtures: the owner the overview shows for a word against the owner stage 0
     * dispatches it to. The expected side is written out per word from {@code realMain}'s order
     * (early namespace, forced backend, compiler, wrapper table, declared plugin verb), not
     * computed, so a change in {@code owner} that moves a word fails here; the displayed side
     * is rendered from a context {@code helpContext} produced.
     */
    static void commandOwnership() throws Exception {
        String sha = "a".repeat(64);
        // myverb is free; check, pin and wrapper are claimed by the compiler or the wrapper.
        flixw.Lock lock = new flixw.Lock("0.76.2", "https://x/f.jar", sha, "flix/flix", null, null,
            new java.util.TreeMap<>(java.util.Map.of(
                "m", new flixw.PluginDep("1.0.0", sha, "https://x/p.jar", "d", "myverb"),
                "n", new flixw.PluginDep("1.0.0", sha, "https://x/q.jar", "d", "check"),
                "o", new flixw.PluginDep("1.0.0", sha, "https://x/r.jar", "d", "pin"),
                "p", new flixw.PluginDep("1.0.0", sha, "https://x/s.jar", "d", "wrapper"))));
        List<String> cv = List.of("check", "build", "run", "wrapper", "pin", "completion");
        // word -> owner per backend: "" is ordinary dispatch.
        String[][] expect = {
            // word        ""        wrapper     compiler
            { "check",     "compiler", "compiler", "compiler" },
            { "build",     "compiler", "compiler", "compiler" },
            { "wrapper",   "wrapper",  "wrapper",  "wrapper"  },   // before routing, any backend
            { "completion", "compiler", "compiler", "compiler" }, // the compiler claims it
            // pin is answered before dispatch (the documented repair), unless the compiler is forced
            { "pin",       "wrapper",  "wrapper",  "compiler" },
            { "info",      "wrapper",  "wrapper",  "compiler" },
            { "doctor",    "wrapper",  "wrapper",  "compiler" },
            { "plugin",    "wrapper",  "wrapper",  "compiler" },
            { "myverb",    "plugin",   "plugin",   "compiler" },
        };
        String[] backends = { null, "wrapper", "compiler" };
        for (int k = 0; k < backends.length; k++) {
            String tag = "owner[backend=" + backends[k] + "]: ";
            java.util.Map<String, String> shown = displayedOwners(flixw.helpContext(null, lock, null, null,
                cv, null, false, backends[k]));
            for (String[] e : expect) {
                eq(tag + e[0] + " is dispatched to", e[k + 1],
                   flixw.owner(e[0], cv, backends[k], lock));
                // A forced compiler gets every word, but only the verbs it implements are listed.
                eq(tag + e[0] + " is displayed as",
                   k == 2 && !cv.contains(e[0]) ? null : e[k + 1], shown.get(e[0]));
                eq(tag + e[0] + " is listed once", null, shown.get(e[0] + "#2"));
            }
            // A plugin verb something else owns is reachable only by its long form.
            for (String n : List.of("n", "o", "p"))
                eq(tag + "plugin " + n + " is listed by its long form", "plugin", shown.get("plugin " + n));
        }
        // completionEarly answers before dispatch, from the cached verb list, even when the compiler
        // is forced; what reaches dispatch was declined there, so dispatch treats it as any other word
        // (the compiler, or a declared plugin) and the screen shows what completionEarly decides.
        List<String> bare = List.of("check");
        for (String b : new String[] { null, "wrapper", "compiler" }) {
            eq("owner: dispatch of a declined completion is the compiler's [backend=" + b + "]",
               "compiler", flixw.owner("completion", bare, b, null));
            java.util.Map<String, String> s0 = displayedOwners(flixw.helpContext(null, null, null, null,
                bare, null, false, b));
            eq("owner: wrapper is listed though the verb list lacks it [backend=" + b + "]", "wrapper", s0.get("wrapper"));
            eq("owner: completion is listed as the wrapper's when the compiler lacks it [backend=" + b + "]",
               "wrapper", s0.get("completion"));
        }
        // A lock may hold any text as a command: `--` must still reach the compiler, and a word
        // with a space or `=` must not break the verb=owner list.
        for (String cmd : new String[] { "--", "a b", "x=y" }) {
            flixw.Lock odd = new flixw.Lock("0.76.2", "https://x/f.jar", sha, "flix/flix", null, null,
                java.util.Map.of("m", new flixw.PluginDep("1.0.0", sha, "https://x/p.jar", "d", cmd)));
            for (String b : new String[] { null, "wrapper" })
                eq("owner: lock command '" + cmd + "' leaves -- to the compiler [backend=" + b + "]",
                   "compiler", flixw.owner("--", cv, b, odd));
            Path f = Files.createTempDirectory("uc-owner-").resolve("ctx.txt");
            Files.writeString(f, flixw.helpContext(null, odd, null, null, cv, null, false, null),
                              StandardCharsets.UTF_8);
            java.util.Map<String, String> ow = flixwcli.Ctx.read(f).owners();
            eq("owner: lock command '" + cmd + "' adds no word to the list", "false",
               String.valueOf(ow.containsKey(cmd) || ow.containsKey("a") || ow.containsKey("b")
                              || ow.containsKey("x") || ow.containsKey("--")));
        }
        eq("owner: an unknown word is the compiler's", "compiler", flixw.owner("frobnicate", cv, null, lock));
        eq("owner: -- is the compiler's", "compiler", flixw.owner("--", cv, null, lock));
        // The completion model is the same tree: the node a forced wrapper owns carries the
        // wrapper's flags, and the one the compiler owns does not.
        for (String b : new String[] { null, "wrapper", "compiler" }) {
            Path f = Files.createTempDirectory("uc-owner-").resolve("ctx.txt");
            Files.writeString(f, flixw.helpContext(null, lock, null, null, cv, null, false, b),
                              StandardCharsets.UTF_8);
            picocli.CommandLine.Model.CommandSpec t = flixwcli.tree(flixwcli.Ctx.read(f), "flixw", false);
            eq("owner: tree pin carries the wrapper's flags unless the compiler is forced [" + b + "]",
               String.valueOf(!"compiler".equals(b)), String.valueOf(t.subcommands().get("pin").getCommandSpec()
                                                          .optionsMap().containsKey("--refresh")));
            eq("owner: tree wrapper carries the wrapper's flags [" + b + "]", "true",
               String.valueOf(t.subcommands().get("wrapper").getCommandSpec()
                               .optionsMap().containsKey("--upgrade")));
        }
        // A stage 0 that sends no owners: the verb lists give the same answer as before the key.
        Path legacy = Files.createTempDirectory("uc-owner-").resolve("ctx.txt");
        Files.writeString(legacy, "contract=1\ncompilerVerbs=check wrapper\nwrapperVerbs=info\n"
                                + "\nplugins:\nm\t1\t" + sha + "\t\td\tmyverb\n", StandardCharsets.UTF_8);
        eq("owner: without the key, the lists decide", "{check=compiler, wrapper=wrapper, info=wrapper,"
           + " completion=wrapper, myverb=plugin}", String.valueOf(flixwcli.Ctx.read(legacy).owners()));
    }

    /**
     * Stage 0's request to the help companion, produced by the real {@code helpContext} and
     * read by the real {@code Ctx.read}: what the producer writes is what the consumer gets.
     *
     * <p>Every list and every free-text value crosses the boundary here, because the two
     * halves are written in different files and agreed on by comment alone.
     */
    static void companionContract() throws Exception {
        Path request = Files.createTempFile("uc-slots-", ".txt");
        Files.writeString(request, flixw.helpContext(null, null, null, null, List.of(), null, false, null));
        for (List<String> rest : List.of(List.<String>of(), List.of("task"))) {
            String[] plainArgs = flixw.helpArgs(request, rest, List.of()).toArray(String[]::new);
            Ran plainRun = runCaptured(plainArgs);
            for (List<String> opts : List.of(List.of("-Xmx512m"), List.of(""), List.of("", "-Xmx512m"))) {
                List<String> argv = flixw.helpArgs(request, rest, opts);
                eq("request: three slots precede JVM tokens " + rest + opts, "4", String.valueOf(argv.size() - opts.size()));
                eq("request: JVM tokens stay opaque " + rest + opts, opts.toString(), argv.subList(Math.min(4, argv.size()), argv.size()).toString());
                Ran actual = runCaptured(argv.toArray(String[]::new));
                eq("request: missing topic/name status " + rest + opts, String.valueOf(plainRun.rc()), String.valueOf(actual.rc()));
                eq("request: missing topic/name output " + rest + opts, plainRun.out(), actual.out());
                eq("request: missing topic/name diagnostic " + rest + opts, plainRun.err(), actual.err());
            }
        }
        for (List<String> rest : List.of(List.of("--Xhelp"), List.of("flix", "--Xhelp"),
                                        List.of("flix-direct", "check", "--help"))) {
            List<String> argv = flixw.helpArgs(request, rest, List.of("-Xmx512m"));
            eq("request: explicit help flag slot " + rest, rest.get(rest.size() - 1), argv.size() > 3 ? argv.get(3) : "<missing>");
            eq("request: help flag does not consume JVM token " + rest, "-Xmx512m", argv.size() > 4 ? argv.get(4) : "<missing>");
        }
        String currentRequest = Files.readString(request);
        Ran modern = runCaptured(flixw.helpArgs(request, List.of("task"), List.of()).toArray(String[]::new));
        for (String version : List.of("", "contract=1\n")) {
            Files.writeString(request, currentRequest.replace("contract=2\n", version));
            Ran legacy = runCaptured(request.toString(), "task");
            eq("request: old producer still renders tasks " + version, modern.out(), legacy.out());
            eq("request: old producer status " + version, String.valueOf(modern.rc()), String.valueOf(legacy.rc()));
        }
        // Tab and newline are legal in a Unix path and rejected by Windows (InvalidPathException),
        // so those paths are built only off Windows; there a backslash and spaces stand in. The
        // escape round trip over strings alone is checked on every platform just below.
        boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                            .startsWith("windows");
        Path root = Paths.get(win ? "C:\\uc root\\back\\slash" : "/tmp/uc root\ttab\\back\nnl");
        Path jar = Paths.get(win ? "C:\\uc jar dir\\flix jar.jar" : "/tmp/uc jar dir/flix\ttab\nnl.jar");
        Path javaExe = Paths.get(win ? "C:\\uc java\\bin\\java.exe" : "/opt/uc java\\bin/java");
        String desc = "two words\ttab \\n literal\nnewline";
        for (String raw : new String[]{"a b", "tab\there", "nl\nhere", "cr\rhere", "back\\slash",
                                       "lit\\n", "trail\\", "C:\\x y\\z", "", "k=v", "end:"}) {
            Path one = Files.createTempDirectory("uc-contract-").resolve("ctx.txt");
            Files.writeString(one, "contract=1\n" + flixw.kv("projectRoot", raw)
                                 + flixw.kv("javaExe", "x") + "\ntasks:\n"
                                 + flixw.esc(raw) + "\t" + flixw.esc(raw) + "\n", StandardCharsets.UTF_8);
            flixwcli.Ctx r = flixwcli.Ctx.read(one);
            eq("contract: string round trip of '" + flixw.esc(raw) + "' (value)", raw, r.get("projectRoot"));
            if (!raw.isEmpty()) eq("contract: string round trip of '" + flixw.esc(raw) + "' (row)", raw + "|" + raw,
               r.rows("tasks").size() == 1 ? r.rows("tasks").get(0)[0] + "|" + r.rows("tasks").get(0)[1]
                                           : "rows=" + r.rows("tasks").size());
        }
        flixw.Lock lock = new flixw.Lock("0.75.3", "https://x/f.jar", "a".repeat(64),
            "flix/flix", null, null, java.util.Map.of("m",
                new flixw.PluginDep("1.0.0", "b".repeat(64), "https://x/p.jar", desc, "metrics")));
        List<String> verbs = List.of("check", "build", "run");
        Path file = Files.createTempDirectory("uc-contract-").resolve("ctx.txt");
        Files.writeString(file, flixw.helpContext(root, lock, jar,
            new flixw.Jvm(javaExe, 21, "test"), verbs, null, false, null), StandardCharsets.UTF_8);
        flixwcli.Ctx c = flixwcli.Ctx.read(file);

        List<String> fallback = new ArrayList<>(flixw.WRAPPER_VERBS);
        for (String v : flixw.BUILTIN_VERBS) if (!fallback.contains(v)) fallback.add(v);
        java.util.Collections.sort(fallback);
        eq("contract: fallbackVerbs keeps every verb", String.join("|", fallback),
           String.join("|", c.words("fallbackVerbs")));
        eq("contract: compilerVerbs keeps every verb", "check|build|run",
           String.join("|", c.words("compilerVerbs")));
        eq("contract: projectRoot survives its special characters", root.toString(),
           c.get("projectRoot"));
        eq("contract: compilerJar survives", jar.toString(), c.get("compilerJar"));
        eq("contract: javaExe survives", javaExe.toString(), c.get("javaExe"));
        List<String[]> plugins = c.rows("plugins");
        eq("contract: one plugin row", "1", String.valueOf(plugins.size()));
        if (plugins.size() == 1) {
            eq("contract: plugin row keeps six fields", "6", String.valueOf(plugins.get(0).length));
            eq("contract: plugin description survives", desc,
               plugins.get(0).length > 4 ? plugins.get(0)[4] : "(missing)");
            eq("contract: plugin command survives", "metrics",
               plugins.get(0).length > 5 ? plugins.get(0)[5] : "(missing)");
        }

        // What a person sees: help for a stock verb while no compiler layout was parsed.
        Path plain = Files.createTempDirectory("uc-contract-").resolve("ctx.txt");
        Files.writeString(plain, flixw.helpContext(null, null, null, null, List.of(), null, false, null),
                          StandardCharsets.UTF_8);
        java.io.PrintStream realErr = System.err;
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(err, true, StandardCharsets.UTF_8));
        try { flixwcli.run(new String[]{plain.toString(), "build"}); }
        finally { System.setErr(realErr); }
        flixwcli.Ctx none = flixwcli.Ctx.read(plain);
        eq("contract: an absent root is empty, not 'null'", "", none.get("projectRoot"));
        eq("contract: an absent jar is empty, not 'null'", "", none.get("compilerJar"));
        eq("contract: a fallback verb is a help topic", "false",
           String.valueOf(err.toString(StandardCharsets.UTF_8).contains("no help topic")));

        // Versioning. The producer names its contract on the first line, the reader accepts
        // that number, and any other is refused with a diagnostic and a non-zero status
        // rather than rendered from keys whose meaning it cannot know.
        String text = Files.readString(file, StandardCharsets.UTF_8);
        eq("contract: the producer's first line is its version", "contract=" + flixwcli.CONTRACT,
           text.split("\n", 2)[0]);
        eq("contract: the reader parses it", String.valueOf(flixwcli.CONTRACT),
           String.valueOf(c.contract));
        // A companion from before the field splits the list on spaces only.
        eq("contract: fallbackVerbs splits on spaces alone", String.valueOf(fallback.size()),
           String.valueOf(text.lines().filter(l -> l.startsWith("fallbackVerbs="))
                              .findFirst().get().substring(14).split(" +").length));
        Path newer = Files.createTempDirectory("uc-contract-").resolve("ctx.txt");
        for (String bad : new String[]{"3", "99", "x", "-1", ""}) {
            Files.writeString(newer, "contract=" + bad + "\nflixwVersion=1\n", StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder();
            int rc = runHelpCapture(new String[]{newer.toString(), "pin"}, out);
            eq("contract: version '" + bad + "' is refused", "87", String.valueOf(rc));
            eq("contract: version '" + bad + "' renders nothing", "", out.toString());
        }
        java.io.ByteArrayOutputStream e3 = new java.io.ByteArrayOutputStream();
        java.io.PrintStream prev3 = System.err;
        System.setErr(new java.io.PrintStream(e3, true, StandardCharsets.UTF_8));
        try {
            Files.writeString(newer, "contract=3\n", StandardCharsets.UTF_8);
            flixwcli.run(new String[]{newer.toString(), "pin"});
        } finally { System.setErr(prev3); }
        String diag = e3.toString(StandardCharsets.UTF_8);
        eq("contract: the diagnostic names both versions", "true",
           String.valueOf(diag.contains("contract 3") && diag.contains("reads contract 2")));

        // Stage 0 from before the field: no version, comma-separated list, raw values.
        Files.writeString(newer, "flixwVersion=0.34.9\nfallbackVerbs=check,build,run\n"
                               + "compilerJar=C:\\tmp\\jar\n", StandardCharsets.UTF_8);
        flixwcli.Ctx old = flixwcli.Ctx.read(newer);
        eq("contract: no field is contract 0", "0", String.valueOf(old.contract));
        eq("contract: contract 0 still reads a comma list", "check|build|run",
           String.join("|", old.words("fallbackVerbs")));
        eq("contract: contract 0 values stay raw", "C:\\tmp\\jar", old.get("compilerJar"));
        Files.writeString(newer, "contract=1\ncompilerJar=C:\\\\tmp\\\\jar\nfallbackVerbs=a,b c\n",
                          StandardCharsets.UTF_8);
        flixwcli.Ctx cur = flixwcli.Ctx.read(newer);
        eq("contract: contract 1 values are unescaped", "C:\\tmp\\jar", cur.get("compilerJar"));
        eq("contract: contract 1 does not split on commas", "a,b|c",
           String.join("|", cur.words("fallbackVerbs")));
    }

    static void unifiedHelpRouting() throws Exception {
        Path ctx = Files.createTempDirectory("uc-help-").resolve("ctx.txt");
        Files.writeString(ctx, "flixwVersion=0.34.9\n");
        StringBuilder capture = new StringBuilder();

        eq("help: local renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "local"}, capture)));
        eq("help: local add renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "local", "add"}, capture)));
        eq("help: examples renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "examples"}, capture)));
        eq("help: examples run renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "examples", "run"}, capture)));
        eq("help: examples-local renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "examples-local"}, capture)));
        eq("help: examples-local run renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "examples-local", "run"}, capture)));
        eq("help: unknown local subcommand returns 89", "89",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "local", "nosuch"}, null)));
        eq("help: unknown examples subcommand returns 89", "89",
           String.valueOf(runHelpCapture(new String[]{ctx.toString(), "examples", "nosuch"}, null)));

        String out = capture.toString();
        eq("help: capture has local usage", "true",
           String.valueOf(out.contains("./flixw local")));
        eq("help: capture has examples usage", "true",
           String.valueOf(out.contains("./flixw examples")));
        eq("help: capture has examples usage", "true",
           String.valueOf(out.contains("Usage: ./flixw examples")));

        Path dummyHelp = Files.createTempFile("uc-help-", ".help");
        Files.writeString(dummyHelp, "The Flix Programming Language 0.76.2\n"
                                   + "Usage: flix [init|check|build|run] [options]\n"
                                   + "Command: check\n  checks project.\n"
                                   + "Command: build\n  builds project.\n"
                                   + "  --threads <value>  threads.\n"
                                   + "The following options are experimental:\n"
                                   + "  --Xbenchmark-code-size [experimental] benchmark.\n");
        Path treeCtx = Files.createTempDirectory("uc-tree-").resolve("ctx.txt");
        Files.writeString(treeCtx, "flixwVersion=0.34.9\n"
                                 + "compilerVersion=0.76.2\n"
                                 + "upstream=true\n"
                                 + "helpFile=" + dummyHelp + "\n"
                                 + "compilerVerbs=check build run\n"
                                 + "wrapperVerbs=examples local pin info doctor validate help plugin task\n"
                                 + "\nplugins:\n"
                                 + "mytool\t1.0.0\t" + "a".repeat(64) + "\t\tRuns mytool\tmyverb\n"
                                 + "secondtool\t2.0.0\t" + "b".repeat(64) + "\t\tRuns secondtool\t\n"
                                 + "\ntasks:\n"
                                 + "fmt-all\tflix fmt\n"
                                 + "zzz-deploy\t./deploy.sh\n");
        flixwcli.Ctx parsed = flixwcli.Ctx.read(treeCtx);
        picocli.CommandLine.Model.CommandSpec tree = flixwcli.tree(parsed, "flixw");
        eq("tree: examples has subcommands in tree", "true",
           String.valueOf(tree.subcommands().get("examples").getSubcommands().containsKey("run")));
        eq("tree: local has subcommands in tree", "true",
           String.valueOf(tree.subcommands().get("local").getSubcommands().containsKey("add")));
        eq("tree: bare plugin verb is in tree", "true",
           String.valueOf(tree.subcommands().containsKey("myverb")));
        eq("tree: plugin namespace has plugin subcommands", "true",
           String.valueOf(tree.subcommands().get("plugin").getSubcommands().containsKey("mytool")
                       && tree.subcommands().get("plugin").getSubcommands().containsKey("secondtool")));
        eq("tree: curated spec root options merged into tree", "true",
           String.valueOf(tree.optionsMap().containsKey("--json")));
        eq("tree: --Xhelp option is on root", "true",
           String.valueOf(tree.optionsMap().containsKey("--Xhelp")));

        // The wrapper verbs carry the arguments their own help screens document: the tree is
        // the model the completions are generated from, so a verb hung in empty completes to
        // nothing after the word.
        for (String[] w : new String[][] { { "pin", "--refresh" }, { "pin", "--fetch" },
                                           { "pin", "--local" }, { "pin", "--java" },
                                           { "doctor", "--fix" }, { "info", "--verbose" },
                                           { "wrapper", "--upgrade" } })
            eq("tree: " + w[0] + " carries " + w[1], "true",
               String.valueOf(tree.subcommands().get(w[0]).getCommandSpec()
                                  .optionsMap().containsKey(w[1])));
        eq("tree: pin keeps its positionals", "2",
           String.valueOf(tree.subcommands().get("pin").getCommandSpec()
                              .positionalParameters().size()));
        eq("tree: task names are attached to the task namespace", "true",
           String.valueOf(tree.subcommands().get("task").getSubcommands().keySet()
                              .containsAll(List.of("fmt-all", "zzz-deploy"))));
        // Value-taking options must say so: stage 0 reads `--java <version>` and `--local <path>`
        // as two words (parsePin), and a flag of arity 0 is what the shells then offer bare.
        // `--editor-jar` is the one stage 0 takes only as a single `--editor-jar=copy|off` token,
        // so only that spelling may be offered; `--editor-jar copy` is refused with FLIXW008.
        picocli.CommandLine.Model.CommandSpec pinNode = tree.subcommands().get("pin").getCommandSpec();
        for (String o : List.of("--java", "--local"))
            eq("tree: pin " + o + " takes one value", "1",
               String.valueOf(pinNode.optionsMap().get(o).arity().max()));
        for (String o : List.of("--refresh", "--fetch", "--stock", "--editor-jar=copy", "--editor-jar=off"))
            eq("tree: pin " + o + " is a bare flag", "0",
               String.valueOf(pinNode.optionsMap().containsKey(o)
                              ? pinNode.optionsMap().get(o).arity().max() : -1));
        // The rendered screen must spell the values the way stage 0 reads them: two words. With
        // picocli's default `=` separator it prints `--java=<version>`, which parsePin refuses.
        StringBuilder pinHelp = new StringBuilder();
        runHelpCapture(new String[]{treeCtx.toString(), "pin"}, pinHelp);
        String pinText = pinHelp.toString();
        eq("help pin: --java <version> is spelled with a space", "true",
           String.valueOf(pinText.contains("--java <version>") && !pinText.contains("--java=<")));
        eq("help pin: --local <path> is spelled with a space", "true",
           String.valueOf(pinText.contains("--local <path>") && !pinText.contains("--local=<")));
        eq("tree: pin offers no bare --editor-jar", "false",
           String.valueOf(pinNode.optionsMap().containsKey("--editor-jar")));
        for (String v : List.of("info", "doctor", "validate"))
            for (picocli.CommandLine.Model.OptionSpec o :
                     tree.subcommands().get(v).getCommandSpec().options())
                eq("tree: " + v + " " + o.longestName() + " is a bare flag (stage 0 parses no value)",
                   "0", String.valueOf(o.arity().max()));
        // The concrete sets, not the factory compared with itself: dropping --stock from pinSpec
        // would leave both sides equal and the completions one flag short.
        eq("tree: pin offers exactly the documented options",
           "[--editor-jar=copy, --editor-jar=off, --fetch, --java, --local, --refresh, --stock]",
           String.valueOf(new java.util.TreeSet<>(pinNode.optionsMap().keySet())));
        eq("tree: doctor offers exactly --fix", "[--fix]",
           String.valueOf(new java.util.TreeSet<>(
               tree.subcommands().get("doctor").getCommandSpec().optionsMap().keySet())));
        eq("tree: info offers exactly -v/--verbose", "[--verbose, -v]",
           String.valueOf(new java.util.TreeSet<>(
               tree.subcommands().get("info").getCommandSpec().optionsMap().keySet())));
        picocli.CommandLine.Model.PositionalParamSpec shellArg =
            tree.subcommands().get("completion").getCommandSpec().positionalParameters().get(0);
        eq("tree: completion requires one shell", "1", String.valueOf(shellArg.arity().min()));
        eq("tree: completion offers these shells", "[bash, zsh, fish, pwsh]",
           String.valueOf(shellArg.completionCandidates()));
        eq("tree: completion keeps its shell positional", "1",
           String.valueOf(tree.subcommands().get("completion").getCommandSpec()
                              .positionalParameters().size()));
        eq("tree: wrapper verbs keep the (wrapper) description", "true",
           String.valueOf(tree.subcommands().get("pin").getCommandSpec().usageMessage()
                              .description()[0].startsWith("(wrapper) ")));
        // A generated script is a snapshot; tasks.toml is edited far more often than the
        // compiler is pinned, so the completions carry the namespace and not its names.
        picocli.CommandLine.Model.CommandSpec forScript = flixwcli.tree(parsed, "flixw", false);
        eq("tree: completion model has the task namespace", "true",
           String.valueOf(forScript.subcommands().containsKey("task")));
        eq("tree: completion model bakes no project task names", "0",
           String.valueOf(forScript.subcommands().get("task").getSubcommands().size()));
        eq("tree: completion model keeps the wrapper flags", "true",
           String.valueOf(forScript.subcommands().get("pin").getCommandSpec()
                                   .optionsMap().containsKey("--refresh")));

        // The PowerShell table gives a node the options its ancestors scope as inherited, and
        // only those. No node in the real tree scopes one, so a model that does is built here.
        var inhRoot = picocli.CommandLine.Model.CommandSpec.create().name("flixw");
        inhRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--shared").arity("1")
            .scopeType(picocli.CommandLine.ScopeType.INHERIT).build());
        inhRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--rootonly").build());
        var inhMid = picocli.CommandLine.Model.CommandSpec.create().name("mid");
        inhRoot.addSubcommand("mid", new picocli.CommandLine(inhMid));
        inhMid.addSubcommand("leaf", new picocli.CommandLine(
            picocli.CommandLine.Model.CommandSpec.create().name("leaf")));
        // Added after the subcommands: picocli still copies it down to the leaf.
        inhRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--late").arity("1")
            .scopeType(picocli.CommandLine.ScopeType.INHERIT).build());
        StringBuilder inhOut = new StringBuilder();
        java.io.PrintStream inhReal = System.out;
        System.setOut(new java.io.PrintStream(new java.io.ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int o, int l) {
                inhOut.append(new String(b, o, l, StandardCharsets.UTF_8));
            }
        }, true, StandardCharsets.UTF_8));
        try { flixwcli.pwsh(inhRoot); } finally { System.setOut(inhReal); }
        String inhLeaf = inhOut.toString().lines().filter(l -> l.startsWith("$global:flixwNodes['mid leaf'] = ")).findFirst().orElse("");
        eq("pwsh: a nested node inherits the option and its value slot",
           "$global:flixwNodes['mid leaf'] = @{ c = @(); o = @('--shared','--late'); v = @('--shared','--late') }", inhLeaf);
        eq("pwsh: a nested node does not inherit an option left unscoped", "false",
           String.valueOf(inhLeaf.contains("--rootonly")));

        // Only a required value is a slot: an option whose value is optional (arity 0..1) is
        // followed by an ordinary candidate, as docs/CONTRACT.md says of `wrapper --purge [days]`.
        var arRoot = picocli.CommandLine.Model.CommandSpec.create().name("flixw");
        arRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--must").arity("1").build());
        arRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--maybe").arity("0..1").build());
        arRoot.addOption(picocli.CommandLine.Model.OptionSpec.builder("--flag").build());
        StringBuilder arOut = new StringBuilder();
        java.io.PrintStream arReal = System.out;
        System.setOut(new java.io.PrintStream(new java.io.ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int o, int l) {
                arOut.append(new String(b, o, l, StandardCharsets.UTF_8));
            }
        }, true, StandardCharsets.UTF_8));
        try { flixwcli.pwsh(arRoot); } finally { System.setOut(arReal); }
        eq("pwsh: only a required value is a value slot",
           "$global:flixwNodes[''] = @{ c = @(); o = @('--must','--maybe','--flag'); v = @('--must') }",
           arOut.toString().lines().filter(l -> l.startsWith("$global:flixwNodes[''] = ")).findFirst().orElse(""));

        // Compiler-first: a verb the pinned compiler implements keeps the compiler's node, and
        // the wrapper's arguments for the same word do not leak onto it.
        // Two contexts: stage 0 already takes compiler verbs out of wrapperVerbs (the second), and
        // the first still lists them, which is what tree()'s own guard is for. Without the guard
        // picocli throws; that is reported as a failed assertion rather than ending the run.
        for (String wv : List.of("pin info doctor task", "info")) {
            String tag = "tree[no owners key, wrapperVerbs=" + wv + "]: ";
            Path clash = Files.createTempDirectory("uc-clash-").resolve("ctx.txt");
            Files.writeString(clash, "flixwVersion=0.34.9\n"
                                   + "compilerVersion=0.76.2\n"
                                   + "compilerVerbs=check pin doctor task completion wrapper\n"
                                   + "wrapperVerbs=" + wv + "\n"
                                   + "\ntasks:\n"
                                   + "fmt-all\tflix fmt\n");
            picocli.CommandLine.Model.CommandSpec clashTree = null;
            try { clashTree = flixwcli.tree(flixwcli.Ctx.read(clash), "flixw"); }
            catch (RuntimeException e) {
                bad(tag + "a compiler-owned word keeps the compiler's node", e.toString());
                continue;
            }
            eq(tag + "a compiler-owned pin keeps none of the wrapper's flags", "false",
               String.valueOf(clashTree.subcommands().get("pin").getCommandSpec()
                                       .optionsMap().containsKey("--refresh")));
            eq(tag + "a compiler-owned doctor keeps none of the wrapper's flags", "false",
               String.valueOf(clashTree.subcommands().get("doctor").getCommandSpec()
                                       .optionsMap().containsKey("--fix")));
            eq(tag + "a compiler-owned task gets no project task names", "0",
               String.valueOf(clashTree.subcommands().get("task").getSubcommands().size()));
            eq(tag + "a compiler-owned completion takes no wrapper shell argument", "0",
               String.valueOf(clashTree.subcommands().get("completion").getCommandSpec()
                                       .positionalParameters().size()));
            eq(tag + "wrapper is answered before routing, so it keeps its flags", "true",
               String.valueOf(clashTree.subcommands().get("wrapper").getCommandSpec()
                                       .optionsMap().containsKey("--upgrade")));
            eq(tag + "a wrapper verb the compiler does not own is still the wrapper's", "true",
               String.valueOf(clashTree.subcommands().get("info").getCommandSpec()
                                       .optionsMap().containsKey("--verbose")));
        }

        // Compiler verb help: renders picocli spec and never delegates to flix compiler
        StringBuilder buildCapture = new StringBuilder();
        eq("help: build help renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{treeCtx.toString(), "flix-direct", "build"}, buildCapture)));
        String buildOut = buildCapture.toString();
        eq("help: build help has --Xhelp", "true", String.valueOf(buildOut.contains("--Xhelp")));
        eq("help: build help excludes experimental options", "false",
           String.valueOf(buildOut.contains("--Xbenchmark-code-size")));
        eq("help: build help does not dump raw compiler usage", "false",
           String.valueOf(buildOut.contains("Usage: flix [init|check|build")));

        StringBuilder buildXCapture = new StringBuilder();
        eq("help: build --Xhelp renders cleanly", "0",
           String.valueOf(runHelpCapture(new String[]{treeCtx.toString(), "flix-direct", "build", "--Xhelp"}, buildXCapture)));
        String buildXOut = buildXCapture.toString();
        eq("help: build --Xhelp renders experimental heading", "true",
           String.valueOf(buildXOut.contains("The following options are experimental:") || buildXOut.contains("The following options and commands are experimental:")));
        eq("help: build --Xhelp renders experimental options", "true",
           String.valueOf(buildXOut.contains("--Xverify")));
        // Main.scala reads cmdOpts.xbenchmark* only in case Command.None, before any
        // subcommand dispatch -- the fix(picocli-spec) commits scoping xbenchmarkFlags to
        // the root flix command made this explicit; build's own devLoop-scoped experimental
        // section must not carry a flag its own code never reads.
        eq("help: build --Xhelp excludes root-only Xbenchmark flags", "false",
           String.valueOf(buildXOut.contains("--Xbenchmark-code-size")));

        eq("isHelpFlag: --help is recognized", "true", String.valueOf(flixw.isHelpFlag("--help")));
        eq("isHelpFlag: -h is recognized", "true", String.valueOf(flixw.isHelpFlag("-h")));
        eq("isHelpFlag: --Xhelp is recognized", "true", String.valueOf(flixw.isHelpFlag("--Xhelp")));
        eq("isHelpFlag: --experimental-help is recognized", "true", String.valueOf(flixw.isHelpFlag("--experimental-help")));
        eq("isHelpFlag: --other is not help", "false", String.valueOf(flixw.isHelpFlag("--other")));
        eq("isHelpFlag: null is not help", "false", String.valueOf(flixw.isHelpFlag(null)));

        eq("exactCompilerHelp: [build, --help]", "true", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build", "--help"))));
        eq("exactCompilerHelp: [build, -h]", "true", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build", "-h"))));
        eq("exactCompilerHelp: [build, --Xhelp]", "true", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build", "--Xhelp"))));
        eq("exactCompilerHelp: [build, --experimental-help]", "true", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build", "--experimental-help"))));
        eq("exactCompilerHelp: [build, --help, extra]", "false", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build", "--help", "extra"))));
        eq("exactCompilerHelp: [build]", "false", String.valueOf(flixw.exactCompilerHelp(java.util.List.of("build"))));

        // Subcommands tagged with helpSection in picocli spec (eff-check, eff-lock)
        var spec0762 = flixwcli.loadSpec("0.76.2").orElseThrow();
        eq("subcommand: eff-check has helpSection experimental", "experimental",
           spec0762.subcommands().get("eff-check").getCommandSpec().helpSection());
        eq("subcommand: eff-lock has helpSection experimental", "experimental",
           spec0762.subcommands().get("eff-lock").getCommandSpec().helpSection());
        eq("section: root has experimental HelpSectionSpec", "true",
           String.valueOf(spec0762.helpSectionSpec("experimental") != null));
        eq("section: emptyMessage is present", "No experimental options for this command.",
           spec0762.helpSectionSpec("experimental").emptyMessage());

        // wantsHelp recognizes help flag anywhere in argument list
        eq("wantsHelp: --help alone", "true", String.valueOf(flixw.wantsHelp(java.util.List.of("--help"))));
        eq("wantsHelp: embedded --help", "true",
           String.valueOf(flixw.wantsHelp(java.util.List.of("--upgrade", "--pre-release", "--global", "--help"))));
        eq("wantsHelp: embedded -h", "true",
           String.valueOf(flixw.wantsHelp(java.util.List.of("--purge", "7", "-h"))));
        eq("wantsHelp: past -- delimiter is ignored", "false",
           String.valueOf(flixw.wantsHelp(java.util.List.of("run", "--", "--help"))));
    }

    /**
     * {@code .flixw/local/editor-jar.toml} round-trips, and {@code ownsEditorJar} is the
     * one check standing between a future {@code ./flixw pin --editor-jar=copy} and
     * silently overwriting a file this project's flixw never created.
     */
    static void editorJarPrefs() throws IOException {
        Path root = Files.createTempDirectory("flixw-editorjar-uc-");
        flixw.writeEditorJarPref(root, "copy", "a".repeat(64));
        flixw.EditorJarPref pref = flixw.readEditorJarPref(root);
        if (pref != null && pref.mode().equals("copy") && pref.sha256().equals("a".repeat(64))) ok();
        else bad("editor-jar: pref round-trips", String.valueOf(pref));

        Path bare = Files.createTempDirectory("flixw-editorjar-uc-bare-");
        if (flixw.readEditorJarPref(bare) == null) ok();
        else bad("editor-jar: no file means no preference", "found one");

        Path link = root.resolve("flix.jar");
        Files.writeString(link, "stub jar bytes");
        flixw.writeEditorJarPref(root, "copy", flixw.sha256(link));
        if (flixw.ownsEditorJar(link, flixw.readEditorJarPref(root))) ok();
        else bad("editor-jar: a copy matching the recorded digest is owned", "not owned");

        flixw.writeEditorJarPref(root, "copy", "b".repeat(64));
        if (!flixw.ownsEditorJar(link, flixw.readEditorJarPref(root))) ok();
        else bad("editor-jar: a copy not matching the recorded digest is a stranger's", "owned");

        if (!flixw.ownsEditorJar(link, null)) ok();
        else bad("editor-jar: with no recorded preference, a regular file is a stranger's", "owned");

        Path hard = root.resolve("hard-flix.jar");
        try {
            Files.createLink(hard, link);
            flixw.writeEditorJarPref(root, "hard", flixw.sha256(hard));
            if (flixw.ownsEditorJar(hard, flixw.readEditorJarPref(root))) ok();
            else bad("editor-jar: a recorded hard link is owned", "not owned");
            Path replacement = root.resolve("replacement.jar");
            Files.writeString(replacement, "replacement bytes");
            if (flixw.tryEditorJarLink(hard, replacement, true) && Files.isSameFile(hard, replacement)) ok();
            else bad("editor-jar: a hard link can replace an owned hard link", "not replaced");
        } catch (UnsupportedOperationException | IOException ignored) {
            ok(); // Hard links need a filesystem that supports them; CI covers Windows itself.
        }

        Path local = root.resolve("local-compiler.jar");
        Files.writeString(local, "local compiler bytes");
        Path localLink = root.resolve("local-flix.jar");
        try {
            Files.createSymbolicLink(localLink, local);
            if (flixw.ownsEditorJar(localLink, null, local.toRealPath())) ok();
            else bad("editor-jar: a link to the selected local compiler is owned", "not owned");
            Files.delete(local);
            if (flixw.ownsEditorJar(localLink, null, local.toAbsolutePath())) ok();
            else bad("editor-jar: a broken link to the selected local compiler is still owned", "not owned");
        } catch (UnsupportedOperationException | IOException ignored) {
            ok(); // The runtime suite probes links too; this keeps the pure test portable.
        }
    }

    /** Local compiler selection is machine state: it never changes the release lock, and
     *  its absolute canonical path plus selection-time digest survive a round-trip. */
    static void localCompilerPrefs() throws IOException {
        Path root = Files.createTempDirectory("flixw-local-compiler-uc-");
        Path jar = root.resolve("build/flix.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "local compiler bytes");
        String digest = flixw.sha256(jar);
        // The selection realMain acts on decides provenance: FLIX_JAR or this file, not FLIX_JAR alone.
        boolean envJar = flixw.env("FLIX_JAR") != null;
        eq("local compiler: no selection is no override", String.valueOf(envJar), String.valueOf(flixw.overridden(root)));
        flixw.writeLocalCompiler(root, jar.toRealPath(), digest);
        eq("local compiler: a selection is an override", "true", String.valueOf(flixw.overridden(root)));
        Path broken = Files.createTempDirectory("flixw-local-compiler-bad-");
        Files.createDirectories(flixw.localCompilerFile(broken).getParent());
        Files.writeString(flixw.localCompilerFile(broken), "not toml\n");
        eq("local compiler: an unreadable selection is an override, not an error", "true",
           String.valueOf(flixw.overridden(broken)));
        // A different error code (FLIXW002, from the TOML value scanner) takes the same path.
        Path unquoted = Files.createTempDirectory("flixw-local-compiler-unquoted-");
        Files.createDirectories(flixw.localCompilerFile(unquoted).getParent());
        Files.writeString(flixw.localCompilerFile(unquoted),
                          "path = /abs/x.jar\nselected_sha256 = \"" + "0".repeat(64) + "\"\n");
        eq("local compiler: an unquoted path value is an override, not an error", "true",
           String.valueOf(flixw.overridden(unquoted)));
        flixw.LocalCompiler selected = flixw.readLocalCompiler(root);
        if (selected != null && selected.path().equals(jar.toRealPath())
            && selected.selectedSha256().equals(digest)) ok();
        else bad("local compiler: state round-trips", String.valueOf(selected));

        flixw.Pin local = flixw.parsePin(java.util.List.of("--local", jar.toString()),
                                         new flixw.Lock("0.76.1", "https://x/f.jar", "a".repeat(64),
                                                        null, null, null, java.util.Map.of()));
        eq("local compiler: pin accepts --local", jar.toString(), local.localJar());
        Path checkoutJar = root.resolve("flix-checkout/out/flix/assembly.dest/out.jar");
        Files.createDirectories(checkoutJar.getParent());
        Files.writeString(checkoutJar, "checkout compiler bytes");
        flixw.LocalCompiler discovered = flixw.selectLocalCompiler(root, checkoutJar.getParent()
            .getParent().getParent().getParent().toString());
        eq("local compiler: checkout resolves Mill assembly", checkoutJar.toRealPath().toString(),
           discovered.path().toString());
        if (flixw.parsePin(java.util.List.of("--stock"), new flixw.Lock("0.76.1", "https://x/f.jar",
                                               "a".repeat(64), null, null, null, java.util.Map.of())).stock()) ok();
        else bad("local compiler: pin accepts --stock", "not selected");
    }

    /**
     * {@code flixw-local.java}'s manifest reading and {@code packages.toml} round-trip --
     * the pure logic behind {@code local add/list/remove}, exercised with no compiler and
     * no overlay, the same way {@link #editorJarPrefs} exercises the editor-jar file
     * format without a real cache or JAR.
     */
    static void localOverrides() throws IOException {
        String pkg = "[package]\n"
                   + "name        = \"demo\"\n"
                   + "version     = \"1.2.3\"\n"
                   + "repository  = \"github:acme/demo\"\n"
                   + "flix        = \"0.75.3\"\n";
        eq("local: packageField reads repository", "github:acme/demo",
           flixwlocal.packageField(pkg, "repository"));
        eq("local: packageField reads version", "1.2.3", flixwlocal.packageField(pkg, "version"));
        eq("local: packageField is absent when the field is absent", null,
           flixwlocal.packageField(pkg, "modules"));

        String deps = "[dependencies]\n"
                    + "\"github:acme/demo\" = \"1.2.3\"\n"
                    + "\"github:acme/other\" = { version = \"4.5.6\", security = \"unrestricted\" }\n";
        eq("local: dependencyVersion reads a bare-string entry", "1.2.3",
           flixwlocal.dependencyVersion(deps, "github:acme/demo"));
        eq("local: dependencyVersion reads an inline-table entry", "4.5.6",
           flixwlocal.dependencyVersion(deps, "github:acme/other"));
        eq("local: dependencyVersion is absent for an undeclared coordinate", null,
           flixwlocal.dependencyVersion(deps, "github:acme/nope"));

        Path root = Files.createTempDirectory("flixw-local-uc-");
        if (flixwlocal.readOverrides(root).isEmpty()) ok();
        else bad("local: no packages.toml means no overrides", "found some");

        java.util.Map<String, String> overrides = new java.util.LinkedHashMap<>();
        overrides.put("github:acme/demo", "/checkouts/demo");
        flixwlocal.writeOverrides(root, overrides);
        java.util.Map<String, String> got = flixwlocal.readOverrides(root);
        eq("local: packages.toml round-trips one override", "{github:acme/demo=/checkouts/demo}",
           got.toString());

        overrides.put("github:acme/other", "/checkouts/other");
        flixwlocal.writeOverrides(root, overrides);
        eq("local: a second override is written alongside the first", "2",
           String.valueOf(flixwlocal.readOverrides(root).size()));

        overrides.remove("github:acme/demo");
        flixwlocal.writeOverrides(root, overrides);
        java.util.Map<String, String> afterRemove = flixwlocal.readOverrides(root);
        eq("local: removing one override leaves the other", "{github:acme/other=/checkouts/other}",
           afterRemove.toString());

        // A path containing a literal quote or backslash -- plausible on Windows, where
        // every path separator is one -- must round-trip rather than corrupting the file
        // or being read back truncated at the first embedded quote.
        Path oddRoot = Files.createTempDirectory("flixw-local-uc-odd-");
        java.util.Map<String, String> odd = new java.util.LinkedHashMap<>();
        odd.put("github:acme/demo", "C:\\Users\\a\"b\\checkouts\\demo");
        flixwlocal.writeOverrides(oddRoot, odd);
        eq("local: a path with a quote and a backslash round-trips", odd.toString(),
           flixwlocal.readOverrides(oddRoot).toString());

        // Table-scoping: a same-named field in the wrong table must not be read as
        // [package]'s or [dependencies]'s own -- the whole reason packageField/
        // dependencyVersion read tableBlock() rather than the raw manifest text.
        String scoped = "[dependencies]\n"
                       + "version = \"9.9.9\"\n"
                       + "[package]\n"
                       + "name        = \"demo\"\n"
                       + "version     = \"1.2.3\"\n"
                       + "repository  = \"github:acme/demo\"\n";
        eq("local: packageField ignores a same-named field in [dependencies]", "1.2.3",
           flixwlocal.packageField(scoped, "version"));
        String scoped2 = "[package]\n"
                        + "\"github:acme/demo\" = \"9.9.9\"\n"
                        + "[dependencies]\n"
                        + "\"github:acme/demo\" = \"1.2.3\"\n";
        eq("local: dependencyVersion ignores a same-named entry in [package]", "1.2.3",
           flixwlocal.dependencyVersion(scoped2, "github:acme/demo"));

        // Fail-closed reading: a file this writer would never produce must refuse rather
        // than read back as "no overrides", which a subsequent add/remove would then
        // silently overwrite, discarding whatever the corruption had not already lost.
        Path badRoot = Files.createTempDirectory("flixw-local-uc-bad-");
        Files.createDirectories(badRoot.resolve(".flixw").resolve("local"));
        Files.writeString(badRoot.resolve(".flixw").resolve("local").resolve("packages.toml"),
                "this is not a packages.toml at all\n");
        try {
            flixwlocal.readOverrides(badRoot);
            bad("local: a malformed packages.toml fails closed", "read without throwing");
        } catch (flixwlocal.Exit e) { ok(); }

        Path danglingRoot = Files.createTempDirectory("flixw-local-uc-dangling-");
        Files.createDirectories(danglingRoot.resolve(".flixw").resolve("local"));
        Files.writeString(danglingRoot.resolve(".flixw").resolve("local").resolve("packages.toml"),
                "[overrides.\"github:acme/demo\"]\n");
        try {
            flixwlocal.readOverrides(danglingRoot);
            bad("local: a header with no path fails closed", "read without throwing");
        } catch (flixwlocal.Exit e) { ok(); }

        // safeSegment: the last line of defence before a coordinate/version becomes a
        // filesystem path segment in seedOverride -- COORDINATE's character class alone
        // accepts ".." as a segment, so this is what actually stops the climb.
        if (flixwlocal.safeSegment("flix-cubesolve") && flixwlocal.safeSegment("0.4.5")) ok();
        else bad("local: an ordinary segment is safe", "rejected");
        if (!flixwlocal.safeSegment("..") && !flixwlocal.safeSegment(".")
                && !flixwlocal.safeSegment("a/b") && !flixwlocal.safeSegment("a\\b")
                && !flixwlocal.safeSegment("")) ok();
        else bad("local: a traversal or separator segment is unsafe", "accepted");

        if (flixwlocal.isRelativePathArgument("some/relative/path")) ok();
        else bad("local: a relative path argument is recognized", "not recognized");
        if (!flixwlocal.isRelativePathArgument(Paths.get(".").toAbsolutePath().toString())) ok();
        else bad("local: an absolute path argument is not relative", "recognized as relative");
        // Program arguments are opaque strings. A value that the host filesystem refuses
        // to parse as a path must pass through rather than turning an advisory into a crash.
        if (!flixwlocal.isRelativePathArgument("\u0000")) ok();
        else bad("local: an invalid path-shaped argument stays opaque", "recognized as relative");

        // "github:../.." passes COORDINATE's own character class (it allows '.' and '-'
        // in a segment, and does not itself exclude ".."), so seedOverride is the actual
        // last line of defence against a coordinate that would otherwise climb out of
        // overlay/lib/github via Path.resolve("..") -- proven end to end, not just that
        // the character class matches or does not.
        if (flixwlocal.COORDINATE.matcher("github:../..").matches()) ok();
        else bad("local: COORDINATE alone does not exclude '..'", "unexpectedly rejected");
        Path traversalPkg = Files.createTempDirectory("flixw-local-uc-traversal-");
        Files.writeString(traversalPkg.resolve("flix.toml"), "[package]\nversion = \"..\"\n");
        try {
            flixwlocal.seedOverride(Files.createTempDirectory("flixw-local-uc-overlay-"),
                "github:../..", traversalPkg.resolve("nonexistent.fpkg"), traversalPkg);
            bad("local: seedOverride refuses a traversal-shaped coordinate", "did not throw");
        } catch (flixwlocal.Exit e) { ok(); }
    }

    /**
     * `wrapper --upgrade` warms every companion asset of the release it moves to, and
     * reads which ones those are out of that release's own SHA256SUMS rather than a list
     * compiled into this stage 0. An upgrade runs in the *old* wrapper, so a hard-coded
     * list would stop warming the day a new asset shipped, silently.
     */
    static void releaseAssets() {
        String sums = "aa".repeat(32) + "  flixw.java\n"
                    + "bb".repeat(32) + "  flixw-cli.java\n"
                    + "cc".repeat(32) + "  flixw-jdk.java\n"
                    + "dd".repeat(32) + "  flixw-0.24.1.tar.gz\n"
                    + "ee".repeat(32) + "  flixw-0.24.1.zip\n"
                    + "ff".repeat(32) + "  flix.java\n";
        java.util.List<String> got = flixw.publishedAssets(sums);
        eq("assets: companions are found", "[flixw-cli.java, flixw-jdk.java]", got.toString());
        // flixw.java is the wrapper, not a companion to it, and the upgrade installs it by
        // a different route entirely -- warming it would download it a second time.
        eq("assets: flixw.java is not a companion", "false", String.valueOf(got.contains("flixw.java")));
        // Only the flixw- prefix marks a companion asset. A release may publish other
        // .java files beside stage 0 without them being something to fetch and run.
        eq("assets: an unprefixed .java is not one", "false", String.valueOf(got.contains("flix.java")));
        eq("assets: archives are not assets", "false", String.valueOf(got.toString().contains(".zip")));
        // The renderer's picocli ships in the same manifest and must be warmed with the rest,
        // or the first `./flixw help` after an upgrade needs a network the upgrade was meant
        // to make unnecessary. A jar in a flixw release is by construction a dependency this
        // release owns; nothing else gets in there.
        eq("assets: the pinned picocli is a companion", "true", String.valueOf(
            flixw.publishedAssets("ff".repeat(32) + "  " + flixw.PICOCLI_ASSET + "\n")
                 .contains(flixw.PICOCLI_ASSET)));
        // Not "any jar". A release that later publishes an artifact for a reader rather than
        // a runtime must not be downloaded by every upgrade because it happened to be a jar.
        eq("assets: an unnamed jar is not a companion", "false", String.valueOf(
            flixw.publishedAssets("ff".repeat(32) + "  something-else-1.0.jar\n")
                 .contains("something-else-1.0.jar")));
        eq("assets: an empty manifest yields none", "0", String.valueOf(flixw.publishedAssets("").size()));
        // GNU coreutils marks binary mode with a * before the name, which is the default
        // on Windows. A mirror whose digests were generated there must still be readable.
        eq("assets: a binary-mode marker is not part of the name",
           "[flixw-jdk.java]",
           flixw.publishedAssets("77".repeat(32) + " *flixw-jdk.java\n").toString());
        eq("assets: and its digest is still found", "88".repeat(32),
           flixw.digestFor("88".repeat(32) + " *flixw-setup.java\n", "flixw-setup.java"));
        // A name repeated in the manifest is one asset, not two fetches of it.
        eq("assets: a repeated name appears once", "1",
           String.valueOf(flixw.publishedAssets("11".repeat(32) + "  flixw-jdk.java\n"
                                             + "22".repeat(32) + "  flixw-jdk.java\n").size()));
        // Warming is best-effort by contract: an unreachable source must return a count,
        // not throw, or an upgrade that already succeeded would report as a failure.
        eq("assets: an unreachable source warms none, and does not throw", "0",
           String.valueOf(flixw.warmAssets("99".repeat(32) + "  flixw-nosuch.java\n", "0.0.1")));
    }

    // ---- 7: pin targets ---------------------------------------------------

    /**
     * `pin` takes an owner/repository and a version in either order, told apart by the
     * slash a version can never contain. None of this needs the network.
     */
    static void pinTargets() {
        // A failed download's advice has to fit the failure: a 404 is a release that is not
        // there, a 5xx is a server having a bad minute -- telling that user to check which
        // release flix.toml names sends them hunting for a mistake they did not make.
        eq("download advice: 404 is a missing release",
           "check that flix.toml names a published release.", flixw.downloadAdvice(404));
        eq("download advice: 5xx is the server's, and transient",
           "the server failed, not the request -- try again in a moment.", flixw.downloadAdvice(500));
        eq("download advice: 503 likewise", flixw.downloadAdvice(500), flixw.downloadAdvice(503));
        flixw.Lock forked = new flixw.Lock("0.75.2+f.1", "https://x/y.jar", "a".repeat(64),
                                         "wstein/flix-fork", null, null, java.util.Map.of());
        flixw.Pin t = flixw.parsePin(java.util.List.of("wstein/flix-fork", "0.75.2+f.1"), null);
        eq("pin: repository then version", "wstein/flix-fork", t.repo());
        eq("pin: version survives its build metadata", "0.75.2+f.1", t.version());

        t = flixw.parsePin(java.util.List.of("0.75.2+f.1", "wstein/flix-fork"), null);
        eq("pin: order does not matter", "wstein/flix-fork", t.repo());

        // The trap this exists to close: a bare re-pin used to rebuild the upstream URL
        // and move a fork-tracking project back to stock, silently, because both are
        // honestly the same version.
        t = flixw.parsePin(java.util.List.of("0.75.2+f.1"), forked);
        eq("pin: a bare re-pin stays on the fork", "wstein/flix-fork", t.repo());
        t = flixw.parsePin(java.util.List.of("0.75.2"), null);
        eq("pin: with no lock and no repository it is upstream", "flix/flix", t.repo());
        t = flixw.parsePin(java.util.List.of("flix/flix", "0.75.2"), forked);
        eq("pin: naming upstream leaves the fork", "flix/flix", t.repo());

        // The release tag is the spelling GitHub shows, and flixw builds it itself to reach
        // the asset, so `pin` takes either and records the version. Two spellings of one
        // release must not be able to produce two different locks.
        t = flixw.parsePin(java.util.List.of("v0.75.2"), null);
        eq("pin: the release tag spelling normalizes to the version", "0.75.2", t.version());
        t = flixw.parsePin(java.util.List.of("wstein/flix-fork", "v0.75.2+f.1"), null);
        eq("pin: a tag keeps its build metadata", "0.75.2+f.1", t.version());
        eq("pin: a tag does not disturb the repository", "wstein/flix-fork", t.repo());
        eq("pin: both spellings reach the same version",
           flixw.parsePin(java.util.List.of("0.75.2"), null).version(),
           flixw.parsePin(java.util.List.of("v0.75.2"), null).version());

        // owner/repo@version as one token: the shape npm and Go modules train people to
        // reach for by habit, accepted alongside the two-token form.
        t = flixw.parsePin(java.util.List.of("wstein/flix-fork@0.75.3+f.1"), null);
        eq("pin: owner/repo@version splits into repo", "wstein/flix-fork", t.repo());
        eq("pin: owner/repo@version splits into version", "0.75.3+f.1", t.version());
        t = flixw.parsePin(java.util.List.of("wstein/flix-fork@v0.75.3"), null);
        eq("pin: the tag half of owner/repo@tag still normalizes", "0.75.3", t.version());

        // Taken only ahead of a digit: `vNext` is a bad version, not the version `Next`.
        for (java.util.List<String> bad : java.util.List.of(
                java.util.List.<String>of(),
                java.util.List.of("a/b", "c/d", "1.0.0"),
                java.util.List.of("1.0.0", "2.0.0"),
                java.util.List.of("not/a/repo", "1.0.0"),
                java.util.List.of("v"),
                java.util.List.of("vNext"),
                java.util.List.of("vv0.75.2"),
                java.util.List.of("v0.75"),
                java.util.List.of("a/b", "not-a-version"),
                java.util.List.of("wstein/flix-fork@"),              // nothing after '@'
                java.util.List.of("wstein/flix-fork@0.75.3", "0.75.4"))) { // two versions
            try { flixw.parsePin(bad, null); bad("pin: " + bad, "accepted"); }
            catch (flixw.Fail e) { ok(); }
        }

        // --- the java pin ---------------------------------------------------
        t = flixw.parsePin(java.util.List.of("0.75.2", "--java", "21"), null);
        eq("pin: --java rides along with a compiler version", "21", t.java());
        t = flixw.parsePin(java.util.List.of("--java", "21.0.12"), forked);
        eq("pin: --java alone needs no compiler version", null, t.version());
        eq("pin: ...and keeps the repository", "wstein/flix-fork", t.repo());
        eq("pin: ...and takes an exact version", "21.0.12", t.java());
        t = flixw.parsePin(java.util.List.of("--java", "none"), forked);
        eq("pin: --java none clears it", null, t.java());
        if (t.clearJava()) ok(); else bad("pin: --java none", "did not ask to clear");

        for (java.util.List<String> bad : java.util.List.of(
                java.util.List.of("--java"),                    // no value
                java.util.List.of("--java", "17"),              // below the compiler's floor
                java.util.List.of("--java", "21+"),             // not a dotted number
                java.util.List.of("--java", "latest"),
                java.util.List.of("--jaba", "21"),              // not an option we know
                java.util.List.of("--java", "21", "--java", "22"))) {
            try { flixw.parsePin(bad, forked); bad("pin: " + bad, "accepted"); }
            catch (flixw.Fail e) { ok(); }
        }
        // A --java-only pin with no lock has nothing to keep, and says so rather than
        // inventing a compiler.
        try { flixw.parsePin(java.util.List.of("--java", "21"), null); bad("pin: --java with no lock", "accepted"); }
        catch (flixw.Fail e) { ok(); }

        // --- --refresh ------------------------------------------------------
        // It rewrites the lock from the lock, so it needs one and takes nothing else.
        // Accepting `pin 0.75.3 --refresh` would have to mean one of two different
        // requests, and picking either silently is how a repair loses a pin.
        t = flixw.parsePin(java.util.List.of("--refresh"), forked);
        if (t.refresh()) ok(); else bad("pin: --refresh", "did not ask for a refresh");
        eq("pin: --refresh moves no version", null, t.version());
        eq("pin: --refresh moves no repository", null, t.repo());
        eq("pin: --refresh moves no java pin", null, t.java());
        if (!t.clearJava()) ok(); else bad("pin: --refresh", "asked to clear the java pin");

        for (java.util.List<String> bad : java.util.List.of(
                java.util.List.of("--refresh", "0.75.2"),        // a version is a different request
                java.util.List.of("0.75.2", "--refresh"),
                java.util.List.of("--refresh", "flix/flix"),
                java.util.List.of("--refresh", "--java", "21"))) {
            try { flixw.parsePin(bad, forked); bad("pin: " + bad, "accepted"); }
            catch (flixw.Fail e) { ok(); }
        }
        // Nothing to rewrite, and nothing to guess at.
        try { flixw.parsePin(java.util.List.of("--refresh"), null); bad("pin: --refresh with no lock", "accepted"); }
        catch (flixw.Fail e) { ok(); }

        // Matching is a prefix cut at a dot, so 21 accepts every 21.x and nothing else.
        record M(String pin, String version, boolean want) {}
        for (M m : java.util.List.of(
                new M("21", "21.0.12", true), new M("21", "21", true),
                new M("21.0", "21.0.12", true), new M("21.0.12", "21.0.12", true),
                new M("21", "2", false), new M("2", "21", false),
                new M("21", "22.0.1", false), new M("21.0.12", "21.0.1", false),
                new M("21.1", "21.10.0", false), new M(null, "17", true),
                new M("21", null, false))) {
            if (flixw.satisfiesJavaPin(m.pin(), m.version()) == m.want()) ok();
            else bad("java pin: " + m.pin() + " vs " + m.version(), "wrong verdict");
        }

        System.out.println("  ok   pin targets: repository, version and java parsing");
    }

    // ---- 8: the two help renderers ----------------------------------------

    /**
     * Verb capture has to read two help screens that share no layout.
     *
     * Stock Flix renders with scopt: the verb list is one long `Usage:` line, and every
     * verb repeats as its own `Command:` line. The picocli-based fork wraps that same
     * bracket across four lines and replaces the per-verb lines with an indented
     * `Commands:` block -- against which the scopt-only parser found nothing at all, so
     * the wrapper fell back to its built-in 0.75.x table and lost every verb the fork
     * added. Both fixtures below are the real output of each compiler, abridged in the
     * middle only; the shapes that matter -- the wrap, the indents, the trailing note --
     * are verbatim.
     */
    static void verbs() {
        String scopt = lines(
            "The Flix Programming Language 0.75.2",
            "Usage: flix [init|check|build|build-jar|clean|doc|run|test|repl|eff-lock] [options] <args>...",
            "",
            "Command: init",
            "  creates a new project in the current directory.",
            "Command: check",
            "  checks the current project for errors.",
            "Command: lsp-vscode port",
            "  starts the LSP server and listens on the given port.");
        List<String> got = flixw.parseVerbs(scopt);
        eq("verbs: scopt usage line and Command: lines agree",
           "init check build build-jar clean doc run test repl eff-lock lsp-vscode",
           String.join(" ", got));
        // `Command: lsp-vscode port` carries an argument; only the verb is the verb.
        if (got.contains("port")) bad("verbs: scopt argument is not a verb", "captured 'port'");
        else ok();

        String picocli = lines(
            "The Flix Programming Language",
            "0.75.2+fork.wstein.260807.1.88.ge3027b3e2.dirty",
            "Usage: flix [init|check|capabilities|stubs|build|build-jar|",
            "             clean|doc|run|test|repl|bsp|bsp-install|",
            "             eff-lock] [options] <file>...",
            "      <file>...             input Flix source code files.",
            "  -h, --help                prints this usage information.",
            "      --threads=<n>         number of threads to use for compilation.",
            "Commands:",
            "  init          interactively creates a new project in an optional directory.",
            "  check         checks the current project for errors.",
            "  capabilities  reports the tooling contract this compiler speaks.",
            "  stubs         writes compile-only Java stubs for the @Export-ed defs.",
            "  build         builds (i.e. compiles) the current project.",
            "  build-jar     builds a jar-file from the current project.",
            "  clean         recursively removes class files from the build directory.",
            "  doc           generates API documentation.",
            "  run           runs main for the current project.",
            "  test          runs the tests for the current project.",
            "  repl          starts a repl for the current project, or provided Flix source",
            "                  files.",
            "  bsp           starts the Build Server Protocol server on stdio.",
            "  bsp-install   writes '.bsp/flix.json' so an editor can find the BSP server.",
            "  eff-lock      locks the current effect signatures.",
            "Experimental options and commands are omitted. Run 'flix --Xhelp' to list them.");
        List<String> fork = flixw.parseVerbs(picocli);
        eq("verbs: picocli wrapped usage and Commands: block agree",
           "init check capabilities stubs build build-jar clean doc run test repl"
         + " bsp bsp-install eff-lock",
           String.join(" ", fork));
        // The wrapped description line is indented far deeper than an entry, and the
        // closing note is not indented at all. Neither is a verb.
        for (String phantom : List.of("files.", "Experimental", "h", "help", "threads", "file"))
            if (fork.contains(phantom)) bad("verbs: picocli phantom", "captured '" + phantom + "'");
            else ok();

        // An options-only bracket is not a verb list, and must not be mistaken for one now
        // that the usage match may span lines and so reaches further than it used to.
        eq("verbs: [options] alone yields nothing", "",
           String.join(" ", flixw.parseVerbs(lines("Usage: flix [options] <args>..."))));

        // Degradation is the contract: unreadable help returns too few verbs, and
        // captureVerbs turns that into FLIXW010 rather than a dead wrapper.
        eq("verbs: unparseable help yields nothing", "",
           String.join(" ", flixw.parseVerbs(lines("impostor: no usage here"))));

        // The same two headers carry the version, and neither puts it where the other does:
        // scopt on the product line, picocli on the line after it, with build metadata.
        // Reading it is what lets flixw notice a lock that misnames the compiler it pins.
        eq("version: scopt reports on the product line", "0.75.2",
           flixw.parseReportedVersion(scopt));
        eq("version: picocli reports on the line below, metadata and all",
           "0.75.2+fork.wstein.260807.1.88.ge3027b3e2.dirty",
           flixw.parseReportedVersion(picocli));

        // Absent is not an error: it is the absence of a second opinion, and a fork that
        // prints no version must not become a project that cannot run.
        eq("version: a header without one reports nothing", null,
           flixw.parseReportedVersion(lines("Some Other Compiler", "Usage: x [a|b]")));
        // Only the header. An option default or an example further down is text about
        // something else, and reading one as the compiler's identity would report a
        // mismatch against nothing.
        eq("version: a version below the header is not the compiler's", null,
           flixw.parseReportedVersion(lines("The Flix Programming Language", "Usage: flix",
                                            "Commands:", "  init   scaffolds 1.2.3")));
        // A version-looking run of digits inside a longer token is not a version.
        eq("version: an embedded token is not a version", null,
           flixw.parseReportedVersion(lines("build x1.2.3-rc", "Usage: flix")));

        System.out.println("  ok   verb capture: scopt and picocli help renderers");
        System.out.println("  ok   version: what each renderer reports about itself");
    }

    // ---- 9: the lock schema -----------------------------------------------

    /**
     * The published JSON Schema is rendered from the same list stage 0 validates against,
     * so the interesting question is not whether the renderer works -- lint diffs its
     * output against the committed file every run -- but whether the two dialects agree.
     *
     * Every pattern is compiled by Java on each invocation and by an ECMA-262 engine in
     * whoever's editor. They cannot be compared directly, so they are compared through
     * behaviour: each pattern is exercised against values the hand-written validators
     * already have an opinion about, and the two must reach the same verdict.
     */
    static void lockSchema(Path fixtures) throws IOException {
        lockFixtures(fixtures);
        for (flixw.LockField f : flixw.LOCK_SCHEMA) {
            String label = "schema " + f.name();
            // Anchors are added when the pattern is rendered into JSON, because Java's
            // matches() implies them and JSON Schema's "pattern" does not. One carried in
            // the field itself would be doubled in the published file.
            if (f.pattern().startsWith("^") || f.pattern().endsWith("$"))
                bad(label, "pattern carries its own anchor: " + f.pattern());
            else ok();
            try { java.util.regex.Pattern.compile(f.pattern()); ok(); }
            catch (RuntimeException e) { bad(label, "pattern does not compile: " + e.getMessage()); }
            // A description is what an editor shows on hover, and what a diagnostic reads
            // out; an empty one makes both useless.
            if (f.what().isBlank()) bad(label, "no description");
            else ok();
        }

        // The schema and the validators must not be able to disagree about a value. Each
        // pair below is a pattern and the hand-written check that guards the same key.
        String repo = pattern("compiler", "repo");
        agree("repo", repo, "flix/flix", true);
        agree("repo", repo, "wstein/flix-fork", true);
        agree("repo", repo, "not/a/repo", false);
        agree("repo", repo, "flix", false);
        for (String r : new String[] {"flix/flix", "wstein/flix-fork", "not/a/repo", "flix"}) {
            boolean byPattern = r.matches(repo);
            boolean byValidator = accepts(() -> flixw.checkRepo(r, "unit"));
            if (byPattern != byValidator)
                bad("schema/checkRepo agree on " + q(r), byPattern ? "pattern only" : "validator only");
            else ok();
        }

        String version = pattern("compiler", "version");
        for (String v : new String[] {"0.75.2", "0.75.2+fork.wstein.1", "0.75.2-rc.1",
                                      "v0.75.2", "0.75", "0.75.2+", "latest"}) {
            boolean byPattern = v.matches(version);
            boolean byValidator = accepts(() -> flixw.validateVersion(v, "unit"));
            if (byPattern != byValidator)
                bad("schema/validateVersion agree on " + q(v), byPattern ? "pattern only" : "validator only");
            else ok();
        }

        // validateJavaPin is deliberately stricter than the pattern: it also refuses a
        // Java the compiler cannot run under. The pattern must accept everything it does.
        String java = pattern("java", "version");
        for (String v : new String[] {"21", "21.0.12", "26", "17", "twenty-one", "21+"}) {
            if (accepts(() -> flixw.validateJavaPin(v, "unit")) && !v.matches(java))
                bad("schema/validateJavaPin agree on " + q(v), "validator accepts, pattern rejects");
            else ok();
        }

        // The rendered file is what an editor fetches; these are the parts of it that
        // something outside this repository depends on by name.
        String json = flixw.lockSchemaJson();
        for (String must : new String[] {
                "\"$id\": \"" + flixw.LOCK_SCHEMA_URL + "\"",
                "\"$schema\": \"https://json-schema.org/draft/2020-12/schema\"",
                "\"required\": [\"compiler\"]",
                "\"additionalProperties\": false"}) {
            if (json.contains(must)) ok();
            else bad("schema json", "does not contain " + must);
        }
        if (flixw.LOCK_SCHEMA_URL.contains("/lock-" + flixw.LOCK_SCHEMA_VERSION + ".schema.json")) ok();
        else bad("schema url", "does not carry the format version: " + flixw.LOCK_SCHEMA_URL);

        // Every declared key has to reach the file, and reach it escaped: the patterns are
        // full of backslashes, and a literal one would make the JSON unparseable.
        for (flixw.LockField f : flixw.LOCK_SCHEMA) {
            String want = "\"pattern\": \"^" + f.pattern().replace("\\", "\\\\") + "$\"";
            if (json.contains("\"" + f.key() + "\": {") && json.contains(want)) ok();
            else bad("schema json " + f.name(), "missing key or unescaped pattern");
        }
        eq("schema json escapes a quote", "\"a\\\"b\"", flixw.jsonString("a\"b"));
        eq("schema json escapes a backslash", "\"a\\\\b\"", flixw.jsonString("a\\b"));

        System.out.println("  ok   lock schema: " + flixw.LOCK_SCHEMA.size()
                         + " keys, rendered and cross-checked against the validators");
    }

    /**
     * Every fixture in `tests/schema/`, through the validator that runs on each invocation.
     *
     * The directory a fixture is filed under is its expected verdict, so a new case is a
     * new file and nothing else -- see tests/schema/README.md for what each one means. CI
     * runs taplo over `valid/` and `invalid/` against the published schema, which is the
     * other half of this: these two rows must hold for both validators, and the remaining
     * two are where they are specified to differ.
     */
    static void lockFixtures(Path dir) throws IOException {
        int n = 0;
        for (String kind : new String[] {"valid", "invalid", "semantic", "advisory"}) {
            for (Path lock : locks(dir.resolve(kind))) {
                String label = "lock fixture " + kind + "/" + lock.getFileName();
                n++;
                boolean accepted;
                String detail = "";
                // The advisory group's whole point is what reaches stderr, so stderr is
                // the assertion rather than noise to scroll past. Restored in a finally,
                // because a swapped System.err outliving a failure would silence the rest
                // of the run.
                java.io.ByteArrayOutputStream noise = new java.io.ByteArrayOutputStream();
                java.io.PrintStream real = System.err;
                System.setErr(new java.io.PrintStream(noise, true, StandardCharsets.UTF_8));
                try { flixw.readLock(lock); accepted = true; }
                catch (flixw.Fail e) { accepted = false; detail = e.getMessage().split("\n")[0]; }
                finally { System.setErr(real); }

                boolean want = kind.equals("valid") || kind.equals("advisory");
                if (accepted == want) ok();
                else if (want) bad(label, "rejected: " + detail);
                else bad(label, "accepted, but this group must be rejected");

                boolean noted = noise.toString(StandardCharsets.UTF_8).contains("FLIXW011");
                if (noted == kind.equals("advisory")) ok();
                else bad(label, noted ? "an unexpected FLIXW011" : "no FLIXW011 for an unknown key");
            }
        }
        // A fixture directory that quietly emptied would turn this whole group into a
        // no-op that still reports ok.
        if (n >= 20) ok();
        else bad("lock fixtures", "only " + n + " fixtures found under " + dir);
        System.out.println("  ok   lock fixtures: " + n + " locks through readLock");
    }

    static List<Path> locks(Path dir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (var s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".toml")).sorted().forEach(out::add);
        }
        return out;
    }

    /** The pattern the schema declares for one key, so a case reads as the key it tests. */
    static String pattern(String table, String key) {
        for (flixw.LockField f : flixw.LOCK_SCHEMA)
            if (f.table().equals(table) && f.key().equals(key)) return f.pattern();
        throw new IllegalStateException("no schema field for [" + table + "] " + key);
    }

    /** True when a validator returns rather than throwing FLIXW. */
    static boolean accepts(Runnable check) {
        try { check.run(); return true; }
        catch (RuntimeException e) { return false; }
    }

    static void agree(String key, String pattern, String value, boolean want) {
        if (value.matches(pattern) == want) ok();
        else bad("schema " + key + " pattern on " + q(value), want ? "rejected" : "accepted");
    }

    // ---- 11: the FLIX_JAR override's containment test ----------------------

    /**
     * `FLIX_JAR` inside flixw's own compiler cache is always a mistake -- those names carry
     * the digest, so a re-pin changes them and the override goes on naming the compiler the
     * project used to pin. Telling the two apart is a prefix test, the shape of test a `..`
     * walks straight through, which is why the shims' JDK marker has a rule of its own.
     */
    static void overrideContainment() {
        Path compilers = flixw.cacheHome().resolve("compilers");
        if (flixw.insideCompilerCache(compilers.resolve("flix-0.75.2-abc.jar"))) ok();
        else bad("override: a cache entry is inside the cache", "reported outside");
        // The whole reason for normalizing first: the right prefix, and not inside.
        if (!flixw.insideCompilerCache(compilers.resolve("..").resolve("..").resolve("evil.jar")))
            ok();
        else bad("override: `..` does not escape the containment test", "reported inside");
        // A sibling sharing the prefix as a *string* is not inside it.
        if (!flixw.insideCompilerCache(Paths.get(compilers + "-elsewhere").resolve("x.jar"))) ok();
        else bad("override: a name-prefix sibling is not inside", "reported inside");
        // The supported use: a jar you built yourself, anywhere else.
        if (!flixw.insideCompilerCache(Paths.get("/tmp/flix-build/flix.jar"))) ok();
        else bad("override: a locally built jar is not a cache entry", "reported inside");
        System.out.println("  ok   override: what counts as flixw's own compiler cache");
    }

    // ---- 10b: examples/ discovery and containment ---------------------------

    /**
     * Offline coverage for flixwexamples's discovery and symlink-containment logic --
     * a shell test would otherwise need a real pinned compiler and a real subprocess
     * launch just to reach it. Uses a plain temp directory tree; needs no project.
     */
    static void examplesDiscovery() throws IOException {
        Path root = Files.createTempDirectory("flixw-examples-uc-");
        try {
            Path ex = root.resolve("examples");
            Files.createDirectories(ex.resolve("cli-tool"));
            Files.createFile(ex.resolve("cli-tool").resolve("flix.toml"));
            Files.createDirectories(ex.resolve("no-manifest"));      // no flix.toml: not listed
            Files.createDirectories(ex.resolve("Bad_Name"));         // fails NAME: not listed
            Files.createFile(ex.resolve("Bad_Name").resolve("flix.toml"));

            List<String> found = flixwexamples.discover(root);
            if (found.equals(List.of("cli-tool"))) ok();
            else bad("examples: discover lists only NAME-conforming dirs with a manifest",
                     found.toString());

            if (flixwexamples.NAME.matcher("cli-tool").matches()
                && !flixwexamples.NAME.matcher("Bad_Name").matches()
                && !flixwexamples.NAME.matcher("-leading-dash").matches()) ok();
            else bad("examples: NAME pattern", "accepted something it should reject, or the reverse");

            Path noEx = Files.createTempDirectory("flixw-examples-uc-none-");
            try {
                if (flixwexamples.discover(noEx).isEmpty()) ok();
                else bad("examples: no examples/ directory discovers nothing", "found something");
            } finally {
                Files.deleteIfExists(noEx);
            }

            // The bug this guards against: canonicalizing examples/ and only ever comparing
            // a *child* against it passes trivially once both have resolved through the same
            // escaping symlink. discover() must refuse before it ever lists anything.
            Path outside = Files.createTempDirectory("flixw-examples-uc-outside-");
            try {
                Files.createFile(outside.resolve("flix.toml"));
                Files.delete(ex.resolve("cli-tool").resolve("flix.toml"));
                Files.delete(ex.resolve("cli-tool"));
                Files.delete(ex.resolve("no-manifest"));
                Files.delete(ex.resolve("Bad_Name").resolve("flix.toml"));
                Files.delete(ex.resolve("Bad_Name"));
                Files.delete(ex);
                try {
                    Files.createSymbolicLink(ex, outside);
                    try {
                        flixwexamples.discover(root);
                        bad("examples: a symlinked examples/ is refused, not enumerated",
                            "discover() returned instead of refusing");
                    } catch (flixwexamples.Exit e) {
                        ok();      // refused, whatever the code -- that is the property under test
                    }
                } catch (java.nio.file.FileSystemException e) {
                    // No symlink privilege on this machine (notably some Windows CI
                    // accounts); the shell suite probes and skips the same case rather
                    // than asserting for the wrong reason, and so does this one.
                }
            } finally {
                try (var walk = Files.walk(outside)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                    });
                }
            }
            System.out.println("  ok   examples: discovery and symlink containment");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    // ---- 10b: the verb-flags-before-<name> grammar in examples ---------------

    /**
     * Offline coverage for the parsing behind {@code examples run [flags] <name>}: which
     * compiler flags take a value, and where the leading run of flags ends. A shell test
     * proves the whole path reaches a real compiler; this proves the split itself is right
     * on inputs a shell test would need a contrived {@code --help} fixture to reach at all.
     */
    static void examplesGrammar() {
        String help = "Usage: flix [run] [options]\n"
                     + "Command: run\n"
                     + "  runs main for the current project.\n"
                     + "\n"
                     + "  --entrypoint <value>     specifies the main entry point.\n"
                     + "  --yes                    automatically answer yes to all prompts.\n"
                     + "  -o, --output <value>     where to write it.\n";
        var valueTaking = flixwexamples.valueTakingOptions(help);
        if (valueTaking.contains("--entrypoint") && valueTaking.contains("--output")
            && valueTaking.contains("-o") && !valueTaking.contains("--yes")) ok();
        else bad("examples: valueTakingOptions arity", valueTaking.toString());

        if (flixwexamples.valueTakingOptions("").isEmpty()
            && flixwexamples.valueTakingOptions(null).isEmpty()) ok();
        else bad("examples: an empty or missing --help yields no known flags", "found some");

        // A value-taking flag consumes the next token; a boolean one does not; an
        // unrecognised flag degrades to zero-arity rather than being refused.
        var split = flixwexamples.splitVerbFlags(
            List.of("--entrypoint", "Foo.main", "cli-tool", "--", "x"), valueTaking);
        if (split.get(0).equals(List.of("--entrypoint", "Foo.main"))
            && split.get(1).equals(List.of("cli-tool", "--", "x"))) ok();
        else bad("examples: a value-taking flag consumes its value", split.toString());

        split = flixwexamples.splitVerbFlags(List.of("--yes", "cli-tool"), valueTaking);
        if (split.get(0).equals(List.of("--yes")) && split.get(1).equals(List.of("cli-tool")))
            ok();
        else bad("examples: a boolean flag does not consume the next token", split.toString());

        split = flixwexamples.splitVerbFlags(List.of("--unknown-flag", "cli-tool"), valueTaking);
        if (split.get(0).equals(List.of("--unknown-flag"))
            && split.get(1).equals(List.of("cli-tool"))) ok();
        else bad("examples: an unrecognised flag degrades to zero-arity", split.toString());

        // A bare "--" can never be a flag, even though it starts with "-": it is always the
        // forwarding boundary, so the scan must stop there rather than consuming it.
        split = flixwexamples.splitVerbFlags(List.of("--", "cli-tool"), valueTaking);
        if (split.get(0).isEmpty() && split.get(1).equals(List.of("--", "cli-tool"))) ok();
        else bad("examples: a bare -- never counts as a flag", split.toString());

        split = flixwexamples.splitVerbFlags(List.of("cli-tool"), valueTaking);
        if (split.get(0).isEmpty() && split.get(1).equals(List.of("cli-tool"))) ok();
        else bad("examples: no leading flags at all leaves <name> untouched", split.toString());

        // Regression: a Windows-captured --help arrives \r\n-terminated, and the trailing \r
        // left after splitting on "\n" fails OPTION_ENTRY's $ anchor on every line -- so raw,
        // unnormalized text silently loses every flag's arity. That is the exact windows-latest
        // CI failure that shipped in 0.26.2 ("no example 'Bogus.main'" instead of reaching the
        // compiler): pin it here so a future change cannot reintroduce it unnoticed.
        String rawCrlfHelp = help.replace("\n", "\r\n");
        if (flixwexamples.valueTakingOptions(rawCrlfHelp).isEmpty()) ok();
        else bad("examples: unnormalized \\r\\n text was expected to lose every flag",
                 flixwexamples.valueTakingOptions(rawCrlfHelp).toString());

        // captureHelp normalizes exactly this way before anything downstream ever parses it;
        // simulate that here rather than spawning a subprocess just to prove the composition.
        String normalizedHelp = rawCrlfHelp.replace("\r\n", "\n").replace('\r', '\n');
        var normalizedValueTaking = flixwexamples.valueTakingOptions(normalizedHelp);
        if (normalizedValueTaking.equals(valueTaking)) ok();
        else bad("examples: valueTakingOptions survives a normalized \\r\\n-terminated --help",
                 normalizedValueTaking.toString());

        System.out.println("  ok   examples: verb-flags-before-<name> grammar");

        // A bare trailing word after "run" can only ever mean a forgotten forwarding
        // boundary -- Flix rejects the shape outright rather than reading it as a file, the
        // one case examples' own dispatch() now shares with the root's autoRunBoundary.
        if (flixw.autoRunBoundary(List.of("run", "foo"))
                 .equals(List.of("run", "--", "foo"))) ok();
        else bad("run: a bare trailing word gets -- inserted",
                 flixw.autoRunBoundary(List.of("run", "foo")).toString());

        // A leading flag is left alone: telling --entrypoint's value from the boundary
        // needs the same value-taking-option knowledge examples' own splitVerbFlags has,
        // which the root does not carry for every compiler verb.
        if (flixw.autoRunBoundary(List.of("run", "--entrypoint", "Foo.main"))
                 .equals(List.of("run", "--entrypoint", "Foo.main"))) ok();
        else bad("run: a leading flag is not touched",
                 flixw.autoRunBoundary(List.of("run", "--entrypoint", "Foo.main")).toString());

        // Already has the boundary: inserting a second one would deliver an empty string as
        // the example's own first argument.
        if (flixw.autoRunBoundary(List.of("run", "--", "foo"))
                 .equals(List.of("run", "--", "foo"))) ok();
        else bad("run: an existing -- is not doubled",
                 flixw.autoRunBoundary(List.of("run", "--", "foo")).toString());

        // No trailing word at all -- nothing to insert a boundary in front of.
        if (flixw.autoRunBoundary(List.of("run")).equals(List.of("run"))) ok();
        else bad("run: no trailing word leaves the list untouched",
                 flixw.autoRunBoundary(List.of("run")).toString());
    }

    // ---- 10: the command tree the completers are generated from -------------

    /**
     * The completion scripts are no longer templates with a verb list substituted in; they
     * are emitted from one picocli {@code CommandSpec}, and picocli's own {@code AutoComplete}
     * produces the bash and zsh ones. So there is nothing here that a unit test can assert
     * about their text without asserting picocli's output, which is picocli's business.
     *
     * <p>What is still flixw's, and is still worth pinning down here, is the *model*: the
     * union that a project with no resolved compiler falls back to. Get that wrong and every
     * shell completes the wrong words, and the end-to-end checks in tests/run.sh -- which do
     * load the generated scripts into real bash and real fish -- would all be verifying a
     * consistent mistake.
     */
    static void completion() throws IOException {
        List<String> want = new ArrayList<>(flixw.WRAPPER_VERBS);
        for (String v : flixw.BUILTIN_VERBS) if (!want.contains(v)) want.add(v);
        want.sort(null);

        // `completion` is deliberately absent from WRAPPER_VERBS: it is answered before the
        // project is resolved, not from the wrapper-verb table, so listing it there would
        // advertise a route that never runs.
        if (!flixw.WRAPPER_VERBS.contains("completion")) ok();
        else bad("completion: the verb is not answered from WRAPPER_VERBS",
                 "it is listed there");

        // The trust-gate verbs stay in the fallback, because a project that cannot reach a
        // compiler is exactly the project whose user needs to type `pin` or `doctor`.
        for (String v : List.of("pin", "info", "doctor", "validate", "help")) {
            if (want.contains(v)) ok();
            else bad("completion: the fallback offers " + v, "missing from the union");
        }
        if (want.contains("check") && want.contains("build") && want.contains("build-classes")
            && want.contains("stat")) ok();
        else bad("completion: the fallback offers current compiler verbs",
                 "BUILTIN_VERBS did not reach the union");
    }

    /**
     * Every {@code WRAPPER_VERBS} entry must render a real description in {@code
     * flixwcli.wrapperDesc}, or it shows up blank in {@code ./flixw help} and {@code
     * ./flixw help wrapper} -- exactly what happened to {@code local}: added to
     * WRAPPER_VERBS in one commit, and only given a description here, by hand, days
     * later. This closes the gap so the next new verb fails a test instead of shipping
     * with a blank line.
     */
    static void wrapperVerbDescriptions() {
        for (String v : flixw.WRAPPER_VERBS) {
            String d = flixwcli.wrapperDesc(v);
            if (d != null && !d.isEmpty()) ok();
            else bad("wrapperDesc: " + q(v) + " has no description",
                     "wrapperDesc returned " + (d == null ? "null" : "an empty string"));
        }
    }


    // ---- committed fixtures: the manifest keys Flix 0.78 and later accept ----

    /**
     * Flix 0.78 and later reject every [package] entry except version, repository and
     * flix (observed with `flix check` on 0.78.0 and 0.79.0: name, description, authors and
     * license are each refused). 0.76 and older require name, description and authors;
     * 0.77.0 accepted a manifest either way. tests/run.sh and CI test against 0.78.0 or
     * later, so no committed fixture manifest may carry another [package] key. The Windows
     * smoke job copies tests/fixtures/smoke and runs the real compiler on it, which is
     * where this went wrong once: the fixture kept the keys after the harness stopped
     * writing them.
     */
    static List<String> packageKeyViolations(String manifest) {
        List<String> allowed = List.of("version", "repository", "flix");
        List<String> found = new ArrayList<>();
        for (var e : flixw.tomlScan(manifest, "fixture manifest").entries())
            if (e.table().equals("package") && !allowed.contains(e.key())) found.add(e.key());
        return found;
    }

    static void fixtureManifests(Path root) throws IOException {
        // The check has to be able to fail: one manifest per way of writing a key Flix 0.78+
        // refuses, and one that must stay accepted.
        String[][] cases = {
            {"name", "[package]\nname = \"x\"\nflix = \"0.79.0\"\n"},
            {"description", "[package]\ndescription = \"x\"\n"},
            {"authors", "[package]\nauthors = [\"x\"]\n"},
            {"modules", "[package]\nmodules = [\"x\"]\n"},
            {"license", "[package]\nlicense = \"MIT\"\n"},
            {"Name", "[package]\nName = \"x\"\n"},
            {"quoted \"name\"", "[package]\n\"name\" = \"x\"\n"},
            {"[ package ] header", "[ package ]\nname = \"x\"\n"},
            {"[package] # comment", "[package] # c\nname = \"x\"\n"},
            {"dotted package.name", "package.name = \"x\"\n"},
        };
        for (String[] c : cases)
            eq("fixture manifest check rejects " + c[0], "true", String.valueOf(!packageKeyViolations(c[1]).isEmpty()));
        eq("fixture manifest check accepts version, repository, flix", "[]", packageKeyViolations(
            "[package]\nversion = \"0.1.0\"\nrepository = \"r\"\nflix = \"0.79.0\"\n").toString());
        eq("fixture manifest check ignores name in [dependencies]", "[]", packageKeyViolations(
            "[package]\nflix = \"0.79.0\"\n[dependencies]\nname = \"x\"\n").toString());

        Path fixtures = root.resolve("tests/fixtures");
        List<Path> manifests = new ArrayList<>();
        if (Files.isDirectory(fixtures)) {
            try (var walk = Files.walk(fixtures)) {
                walk.filter(p -> p.getFileName().toString().equals("flix.toml")).sorted().forEach(manifests::add);
            }
        }
        if (manifests.isEmpty()) { bad("fixture manifests: none found under " + fixtures, "expected at least the smoke project"); return; }
        for (Path m : manifests)
            eq("fixture manifest " + root.relativize(m) + ": only version, repository, flix are allowed in [package] for Flix 0.78+", "[]",
               packageKeyViolations(Files.readString(m, StandardCharsets.UTF_8)).toString());
    }

    static String firstLine(String s) {
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }

    interface Check { void run() throws Exception; }

    /** Runs one group; an exception escaping it is one failed assertion, and the groups after it still run. */
    static void guarded(String name, Check check) {
        try { check.run(); }
        catch (Throwable t) { bad(name + ": threw", String.valueOf(t)); }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args.length > 0 ? args[0] : "tests/corpus");
        Path fixtures = Paths.get(args.length > 1 ? args[1] : "tests/schema");
        Path root = dir.toAbsolutePath().normalize().getParent().getParent();
        if (System.getProperty("flixw.specs.dir") == null && Files.isDirectory(root.resolve("src/assets/picocli")))
            System.setProperty("flixw.specs.dir", root.resolve("src/assets/picocli").toString());
        List<Row> rows = rows(dir);
        corpus(dir, rows);
        adversarial();
        chooser();
        provisioning();
        pinTargets();
        verbs();
        lockSchema(fixtures);
        bounded();
        completion();
        wrapperVerbDescriptions();
        overrideContainment();
        examplesDiscovery();
        examplesGrammar();
        releaseChannel();
        releaseAssets();
        guarded("curatedSpecs", UnitCheck::curatedSpecs);
        guarded("specErrors", UnitCheck::specErrors);
        guarded("specClassification", UnitCheck::specClassification);
        guarded("specReasons", UnitCheck::specReasons);
        guarded("specRepair", UnitCheck::specRepair);
        unifiedHelpRouting();
        companionContract();
        guarded("inspectContract", UnitCheck::inspectContract);
        commandOwnership();
        editorJarPrefs();
        localCompilerPrefs();
        pluginDescription();
        declaredVerbs();
        upgradeUrls();
        upgradeTarget();
        prereleaseChannel();
        localOverrides();
        fixtureManifests(root);
        System.out.println("  unit checks: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
