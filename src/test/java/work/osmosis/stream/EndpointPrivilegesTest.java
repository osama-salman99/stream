package work.osmosis.stream;

import static org.assertj.core.api.Assertions.assertThat;

import eu.osmosis.auth.core.PublicEndpoint;
import eu.osmosis.auth.core.RequiresPrivilege;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Every handler of the app says who may use it, without starting anything: the same rule auth-core
 * enforces at start-up (a method's own annotation over its class's, exactly one of the two kinds, only
 * stream privileges), so a forgotten one is named here as well as refused at start.
 */
class EndpointPrivilegesTest {

    private static final Pattern OURS = Pattern.compile("stream:([a-z0-9-]+|\\*)");

    /** "METHOD /path" of every handler in the app, with who may use it ("public" or the privileges). */
    private static Map<String, String> handlers() throws Exception {
        var scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        Map<String, String> out = new TreeMap<>();
        List<String> problems = new ArrayList<>();
        for (var candidate : scan.findCandidateComponents("work.osmosis.stream")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            RequestMapping onType = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String prefix = onType == null || onType.path().length == 0 ? "" : onType.path()[0];
            for (Method m : type.getDeclaredMethods()) {
                RequestMapping rm = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (rm == null) continue;
                String verb = rm.method().length == 0 ? "ANY" : rm.method()[0].name();
                for (String path : rm.path().length == 0 ? new String[] {""} : rm.path()) {
                    String route = verb + " " + prefix + path;
                    String who = who(type, m, problems, route);
                    out.put(route, who);
                }
            }
        }
        assertThat(problems).as("handlers that do not say who may use them").isEmpty();
        return out;
    }

    private static String who(Class<?> type, Method m, List<String> problems, String route) {
        RequiresPrivilege mReq = AnnotatedElementUtils.findMergedAnnotation(m, RequiresPrivilege.class);
        boolean mPub = AnnotatedElementUtils.hasAnnotation(m, PublicEndpoint.class);
        RequiresPrivilege cReq = AnnotatedElementUtils.findMergedAnnotation(type, RequiresPrivilege.class);
        boolean cPub = AnnotatedElementUtils.hasAnnotation(type, PublicEndpoint.class);
        if ((mReq != null && mPub) || (cReq != null && cPub)) {
            problems.add(route + ": both @RequiresPrivilege and @PublicEndpoint");
            return "?";
        }
        RequiresPrivilege effective = mReq != null ? mReq : (mPub ? null : cReq);
        if (effective == null && !mPub && !cPub) {
            problems.add(route + " (" + type.getSimpleName() + "#" + m.getName() + "): no privilege and not public");
            return "?";
        }
        if (effective == null) return "public";
        for (String p : effective.value()) {
            if (!OURS.matcher(p).matches()) problems.add(route + ": \"" + p + "\" is not a stream privilege");
        }
        return String.join(" or ", effective.value());
    }

    @Test
    void everyHandlerSaysWhoMayUseIt() throws Exception {
        assertThat(handlers()).hasSizeGreaterThanOrEqualTo(10);
    }

    @Test
    void readsNeedViewAndChangesNeedEdit() throws Exception {
        assertThat(handlers()).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("GET /api/library", "stream:view"),
                Map.entry("GET /api/videos/{id}/file", "stream:view"),
                Map.entry("GET /api/videos/{id}/poster", "stream:view"),
                Map.entry("GET /api/videos/{id}/storyboard", "stream:view"),
                Map.entry("GET /api/csrf", "stream:*"),
                // Where a video was left: part of watching, so the TV's account may, without being able to change anything else.
                Map.entry("PUT /api/videos/{id}/position", "stream:watch"),
                Map.entry("PATCH /api/videos/{id}", "stream:edit"),
                Map.entry("DELETE /api/videos/{id}", "stream:edit"),
                Map.entry("POST /api/videos/{id}/restore", "stream:edit"),
                Map.entry("PUT /api/upload/{id}", "stream:edit"),
                // The phone as the TV's remote: the TV listens and says what it plays; only an editor sends it anything.
                Map.entry("GET /api/tv/listen", "stream:watch"),
                Map.entry("POST /api/tv/state", "stream:watch"),
                Map.entry("GET /api/tv", "stream:edit"),
                Map.entry("POST /api/tv/command", "stream:edit"),
                // The TV app's installer: fetched by a TV nobody is signed in on yet, and it holds nothing private.
                Map.entry("GET /tv.apk", "public")));
    }
}
