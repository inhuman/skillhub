package com.iflytek.skillhub.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Class-rule guard for the fixed defect class: a read path (read-only transaction)
 * must not issue a pessimistic lock query.
 *
 * <p>The live instance: PostgreSQL SQLSTATE 25006 — "cannot execute SELECT FOR NO
 * KEY UPDATE in a read-only transaction" — thrown when
 * {@code SelfAssignmentAppService.listSelfSeat}
 * ({@code @Transactional(readOnly = true)}) reused the write helper that calls
 * {@code skills.findLockedById} ({@code @Lock(PESSIMISTIC_WRITE)}, rendered as
 * {@code SELECT … FOR NO KEY UPDATE}).</p>
 *
 * <p>This offline deterministic scan parses the server modules' main sources. It
 * fails when a read-only method (own annotation or class-level default) contains a
 * locking token — {@code findLockedById}, {@code *ForUpdate} finders, {@code @Lock(}
 * — or reaches one through same-class helper calls within one verified hop. A
 * helper's {@code boolean} parameter passed a literal {@code false} is the approved
 * lock-flag pattern ({@code requireResponsibleSkill(id, actorId, false)} /
 * {@code loadPendingApproval(id, rid, false)}) and does not flag; a literal
 * {@code true} gate or a non-literal argument keeps the call ungated (fail-closed).
 * On fork main a2dd6e4 the read path is flagged (RED); after the fix it is not
 * (GREEN); see the fix-shop evidence for the recorded runs.</p>
 */
class ReadOnlyTransactionLockGuardrailTest {

    private static final Pattern LOCK_CALL = Pattern.compile(
            "\\bfindLockedById\\b|\\bfindBy\\w*ForUpdate\\b|\\bfindByIdForUpdate\\b|@Lock\\s*\\(");

    private static final Pattern READ_ONLY_ANN = Pattern.compile(
            "@Transactional\\s*\\([^)]*readOnly\\s*=\\s*true[^)]*\\)");

    private static final Pattern SIGNATURE = Pattern.compile(
            "^\\s*(?:@[\\w.]+(?:\\([^)]*\\))?[\\s\\n]*)*"
                    + "(?:public|protected|private)\\s+(?:static\\s+)?"
                    + "(?:[\\w<>\\[\\].$|]+\\s+)([\\w$]+)\\s*"
                    + "\\(([^)]*)\\)\\s*(?:throws[^{;]+)?\\{",
            Pattern.MULTILINE);

    private static final Set<String> KEYWORDS = Set.of("if", "for", "while", "switch", "catch",
            "synchronized", "return", "throw", "new", "assert", "instanceof");

    private static final List<String> MODULES = List.of(
            "skillhub-app", "skillhub-auth", "skillhub-domain", "skillhub-infra",
            "skillhub-notification", "skillhub-search");

    private record Method(String name, int start, int end, List<Param> params) {}

    /** {@code isBoolean} marks the parameter that gates the lock decision. */
    private record Param(boolean isBoolean) {}

    @Test
    void noReadOnlyPathMayIssueAPessimisticLockQuery() throws IOException {
        List<String> violations = new ArrayList<>();
        Path repo = repoRoot();
        for (String module : MODULES) {
            Path root = repo.resolve("server").resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (var stream = Files.walk(root)) {
                for (Path file : stream.filter(p -> p.toString().endsWith(".java")).toList()) {
                    violations.addAll(scanFile(file, repo));
                }
            }
        }
        assertThat(violations)
                .as("read-only transactions may not reach a pessimistic lock query"
                        + " (SQLSTATE 25006 class)")
                .isEmpty();
    }

    private record Member(Method method, boolean readOnly) {}

    private List<String> scanFile(Path file, Path repo) throws IOException {
        String raw = Files.readString(file);
        String stripped = stripCommentsAndStrings(raw);
        boolean classDefault = hasClassReadOnlyAnnotation(stripped);

        List<Member> members = new ArrayList<>();
        Matcher signature = SIGNATURE.matcher(stripped);
        while (signature.find()) {
            String name = signature.group(1);
            if (KEYWORDS.contains(name)) {
                continue;
            }
            int open = signature.end() - 1;
            int end = matchingBrace(stripped, open);
            if (end < 0) {
                continue;
            }
            String params = signature.group(2);
            List<Param> paramList = new ArrayList<>();
            if (!params.trim().isEmpty()) {
                for (String p : splitTopLevel(params)) {
                    String clean = p.trim().replaceAll("\\b(var|final)\\b", " ").trim();
                    paramList.add(new Param(Pattern.compile("(?:^|\\s)boolean(?:\\s|$)")
                            .matcher(clean).find()));
                }
            }
            // readOnly: the signature match includes any annotation lines above the
            // modifier, so inspect the matched heading itself.
            String heading = signature.group();
            boolean ownTransactional = heading.contains("@Transactional(");
            boolean readOnly = READ_ONLY_ANN.matcher(heading).find()
                    || (!ownTransactional && classDefault);
            members.add(new Member(new Method(name, open, end, paramList), readOnly));
        }

        Map<String, List<Method>> byName = new HashMap<>();
        for (Member member : members) {
            byName.computeIfAbsent(member.method().name(), ignored -> new ArrayList<>())
                    .add(member.method());
        }

        List<String> violations = new ArrayList<>();
        for (Member member : members) {
            if (!member.readOnly()) {
                continue;
            }
            Method readMethod = member.method();
            String body = stripped.substring(readMethod.start(), readMethod.end());
            if (LOCK_CALL.matcher(body).find()) {
                violations.add(describe(file, repo, readMethod, "direct locking call on the read path"));
                continue;
            }
            // One verified hop into same-class helpers, with boolean-gate tracking.
            Set<String> visited = new HashSet<>();
            Deque<String> frontier = new ArrayDeque<>();
            frontier.add(body);
            while (!frontier.isEmpty()) {
                String current = frontier.removeFirst();
                for (CallSite call : callSites(current)) {
                    for (Method helper : byName.getOrDefault(call.target(), List.of())) {
                        if (helper.params().size() != call.args().size()) {
                            continue;
                        }
                        // Type-aware overload resolution: a boolean literal argument
                        // only binds a boolean-typed parameter, and a non-literal
                        // argument only binds a non-boolean parameter. The same-name
                        // lock-flag wrapper (e.g. requireResponsibleSkill(id, actorId,
                        // requestedUserId) delegating with true) therefore never
                        // captures a (…, false) call of the boolean overload.
                        boolean mismatch = false;
                        for (int i = 0; i < helper.params().size(); i++) {
                            boolean argLiteral = isBooleanLiteral(call.args().get(i));
                            if (helper.params().get(i).isBoolean() != argLiteral) {
                                mismatch = true;
                                break;
                            }
                        }
                        if (mismatch) {
                            continue;
                        }
                        boolean gated = false;
                        for (int i = 0; i < helper.params().size(); i++) {
                            if (helper.params().get(i).isBoolean()
                                    && "false".equals(call.args().get(i).trim())) {
                                gated = true;
                            }
                        }
                        String helperBody = stripped.substring(helper.start(), helper.end());
                        if (!gated && LOCK_CALL.matcher(helperBody).find()) {
                            violations.add(describe(file, repo, readMethod,
                                    "reaches the locking helper '" + call.target() + "'"));
                        }
                        String key = call.target() + "/" + call.args().size();
                        if (visited.add(key)) {
                            frontier.add(helperBody);
                        }
                    }
                }
            }
        }
        return violations;
    }

    private static String describe(Path file, Path repo, Method method, String detail) {
        int line = 0;
        String raw;
        try {
            raw = Files.readString(file);
        } catch (IOException e) {
            raw = "";
        }
        String prefix = raw.substring(0, Math.min(method.start(), raw.length()));
        line = prefix.isEmpty() ? 1 : prefix.split("\n", -1).length;
        return repo.relativize(file) + ":" + line + " " + method.name() + " — " + detail;
    }

    private record CallSite(String target, List<String> args) {}

    private static boolean isBooleanLiteral(String arg) {
        String value = arg.trim();
        return "true".equals(value) || "false".equals(value);
    }

    private static List<CallSite> callSites(String text) {
        List<CallSite> sites = new ArrayList<>();
        int pos = 0;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (!Character.isJavaIdentifierStart(c)) {
                pos++;
                continue;
            }
            int end = pos;
            while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
                end++;
            }
            int open = end;
            while (open < text.length() && Character.isWhitespace(text.charAt(open))) {
                open++;
            }
            if (open >= text.length() || text.charAt(open) != '(') {
                pos = end;
                continue;
            }
            boolean receiver = pos > 0
                    && (text.charAt(pos - 1) == '.' || text.charAt(pos - 1) == '$');
            String name = text.substring(pos, end);
            if (receiver || name.isEmpty() || KEYWORDS.contains(name)) {
                pos = end + 1;
                continue;
            }
            int close = matchingParen(text, open);
            if (close < 0) {
                pos = end + 1;
                continue;
            }
            sites.add(new CallSite(name, splitTopLevel(text.substring(open + 1, close))));
            pos = close + 1;
        }
        return sites;
    }

    private static int matchingParen(String text, int openPos) {
        int depth = 0;
        for (int i = openPos; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int matchingBrace(String text, int openPos) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = openPos; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevel(String list) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < list.length(); i++) {
            char c = list.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        parts.add(current.toString());
        return parts;
    }

    /** Blank comments and string/char literals; the line structure is preserved. */
    private static String stripCommentsAndStrings(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean inLine = false;
        boolean inBlock = false;
        boolean inString = false;
        boolean inChar = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            char next = i + 1 < raw.length() ? raw.charAt(i + 1) : 0;
            if (inLine) {
                if (c == '\n') {
                    inLine = false;
                }
                out.append(c == '\n' ? '\n' : ' ');
                continue;
            }
            if (inBlock) {
                if (c == '*' && next == '/') {
                    out.append(' ');
                    out.append(' ');
                    i++;
                    inBlock = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    out.append(' ');
                    out.append(' ');
                    i++;
                } else if (c == '"') {
                    out.append(' ');
                    inString = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    out.append(' ');
                    out.append(' ');
                    i++;
                } else if (c == '\'') {
                    out.append(' ');
                    inChar = false;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (c == '/' && next == '/') {
                out.append(' ');
                out.append(' ');
                i++;
                inLine = true;
                continue;
            }
            if (c == '/' && next == '*') {
                out.append(' ');
                out.append(' ');
                i++;
                inBlock = true;
                continue;
            }
            if (c == '"') {
                out.append(' ');
                inString = true;
                continue;
            }
            if (c == '\'') {
                out.append(' ');
                inChar = true;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static boolean hasClassReadOnlyAnnotation(String stripped) {
        Matcher type = Pattern.compile("\\b(class|interface)\\s+\\w+").matcher(stripped);
        while (type.find()) {
            String window = stripped.substring(Math.max(0, type.start() - 200), type.start());
            if (READ_ONLY_ANN.matcher(window).find()) {
                return true;
            }
        }
        return false;
    }

    private static Path repoRoot() {
        Path repo = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            if (Files.isDirectory(repo.resolve("server").resolve("skillhub-app"))) {
                return repo;
            }
            repo = repo.getParent();
            if (repo == null) {
                break;
            }
        }
        throw new IllegalStateException("cannot locate the repository root");
    }
}
