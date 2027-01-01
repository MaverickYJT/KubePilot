package com.kubepilot.server.f2.discovery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.stereotype.Component;

/**
 * Safe command parser and whitelist aligned with Go collector contract 1.3.
 */
@Component
public class ScriptPolicy {
    private static final String FORBIDDEN_CHARS = ";|&><`$\\\n\r\0";
    private static final Set<String> PS_ARGS = Set.of("-eo", "-ef", "aux", "pid", "args", "comm", "-o");
    private static final Set<String> PRINTENV_VARS = Set.of(
            "JAVA_VERSION", "JAVA_HOME", "APP_NAME", "APP_VERSION", "SERVER_PORT",
            "MANAGEMENT_SERVER_PORT", "THS_VERSION", "TONGWEB_VERSION", "TOMCAT_VERSION",
            "CATALINA_HOME", "CATALINA_BASE", "OTEL_SERVICE_NAME");
    private static final List<String> LS_ROOTS = List.of("/app", "/opt", "/usr/local", "/workspace");

    public List<String> parseScript(Object input) {
        if (input instanceof List<?> || input instanceof Iterable<?>) {
            List<String> argv = new ArrayList<>();
            for (Object item : (Iterable<?>) input) {
                if (item == null) {
                    throw FeatureException.badRequest("command argument must not be null");
                }
                argv.add(String.valueOf(item));
            }
            for (String arg : argv) {
                assertSafeToken(arg);
            }
            return argv;
        }
        if (!(input instanceof String script)) {
            throw FeatureException.badRequest("script or command must be a string or array");
        }
        String trimmed = script.trim();
        if (trimmed.startsWith("[")) {
            try {
                List<Object> parsed = FeatureJson.MAPPER.readValue(trimmed,
                        FeatureJson.MAPPER.getTypeFactory().constructCollectionType(List.class, Object.class));
                return parseScript(parsed);
            } catch (FeatureException ex) {
                throw ex;
            } catch (Exception ex) {
                throw FeatureException.badRequest("Invalid JSON command array");
            }
        }
        assertNoForbiddenChars(script);
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean tokenStarted = false;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
            } else if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                } else {
                    current.append(c);
                }
            } else if (c == '\'') {
                inSingle = true;
                tokenStarted = true;
            } else if (c == '"') {
                inDouble = true;
                tokenStarted = true;
            } else if (Character.isWhitespace(c)) {
                if (tokenStarted || !current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    tokenStarted = false;
                }
            } else {
                current.append(c);
                tokenStarted = true;
            }
        }
        if (inSingle || inDouble) {
            throw FeatureException.badRequest("Unterminated quote in script");
        }
        if (tokenStarted || !current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    public List<String> commandOf(Map<String, Object> probe) {
        Object command = probe.get("command");
        if (command != null && (!(command instanceof String s) || !s.isBlank())) {
            return parseScript(command);
        }
        Object script = probe.get("script");
        if (script != null) {
            return parseScript(script);
        }
        throw FeatureException.badRequest("probe requires script or command");
    }

    public List<String> validateCommand(List<String> command) {
        List<String> errors = validateCommandErrors(command);
        if (!errors.isEmpty()) {
            throw new FeatureException(422, "script_forbidden", String.join("; ", errors));
        }
        return command;
    }

    public List<String> validateCommandErrors(List<String> command) {
        List<String> errors = new ArrayList<>();
        if (command == null || command.isEmpty() || command.size() > 16) {
            errors.add("command must contain 1..16 arguments");
            return errors;
        }
        for (int i = 0; i < command.size(); i++) {
            String arg = command.get(i);
            if (arg == null || arg.isEmpty()) {
                errors.add("argument " + i + " must be non-empty");
            } else if (arg.length() > 256) {
                errors.add("argument " + i + " exceeds 256 chars");
            } else if (containsForbidden(arg)) {
                errors.add("argument " + i + " contains forbidden character");
            }
        }
        if (!errors.isEmpty()) {
            return errors;
        }
        String program = command.get(0);
        if (program.contains("/") || program.contains("\\") || program.startsWith(".")) {
            errors.add("program path is not allowed: " + program);
            return errors;
        }
        switch (program) {
            case "ps" -> {
                if (command.size() < 2 || command.size() > 5) {
                    errors.add("ps requires 1..4 arguments");
                }
                for (int i = 1; i < command.size(); i++) {
                    if (!PS_ARGS.contains(command.get(i))) {
                        errors.add("ps argument not allowed: " + command.get(i));
                    }
                }
            }
            case "cat" -> {
                if (command.size() != 2) {
                    errors.add("cat requires exactly one file argument");
                } else {
                    String path = command.get(1);
                    if (!path.matches("^/proc/[0-9]+/cmdline$") && !path.equals("/proc/version")) {
                        errors.add("cat path not allowed: " + path);
                    }
                }
            }
            case "ls" -> {
                if (command.size() < 2 || command.size() > 4) {
                    errors.add("ls requires 1..3 arguments");
                }
                for (int i = 1; i < command.size(); i++) {
                    String arg = command.get(i);
                    if (arg.equals("-l") || arg.equals("-1")) {
                        continue;
                    }
                    if (arg.startsWith("-")) {
                        errors.add("ls flag not allowed: " + arg);
                        continue;
                    }
                    if (arg.contains("..")) {
                        errors.add("ls path must not contain '..'");
                        continue;
                    }
                    boolean underRoot = LS_ROOTS.stream().anyMatch(root -> arg.equals(root) || arg.startsWith(root + "/"));
                    if (!underRoot) {
                        errors.add("ls path must be under /app,/opt,/usr/local,/workspace: " + arg);
                    }
                }
            }
            case "printenv" -> {
                if (command.size() != 2) {
                    errors.add("printenv requires exactly one variable name");
                } else if (!PRINTENV_VARS.contains(command.get(1))) {
                    errors.add("printenv variable not allowed: " + command.get(1));
                }
            }
            case "java", "nginx", "httpd" -> {
                boolean ok = (program.equals("java") && command.equals(List.of("java", "-version")))
                        || (program.equals("nginx") && command.equals(List.of("nginx", "-v")))
                        || (program.equals("httpd") && command.equals(List.of("httpd", "-v")));
                if (!ok) {
                    errors.add("command not in exact whitelist for " + program);
                }
            }
            default -> errors.add("program not in whitelist: " + program);
        }
        return errors;
    }

    private void assertSafeToken(String arg) {
        if (arg == null || arg.isEmpty()) {
            throw FeatureException.badRequest("command argument must be non-empty");
        }
        assertNoForbiddenChars(arg);
    }

    private void assertNoForbiddenChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (FORBIDDEN_CHARS.indexOf(c) >= 0) {
                throw FeatureException.badRequest("script contains forbidden character: '" + c + "'");
            }
        }
    }

    private boolean containsForbidden(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (FORBIDDEN_CHARS.indexOf(text.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }
}
