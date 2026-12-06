package com.jarglass.engine.deobf;

import org.objectweb.asm.tree.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Post-deobfuscation static security & behavior scanner (Spec Section 10.6).
 * Scans decrypted string constants and resolved method invocations for:
 * <ul>
 *   <li>Discord webhooks & invite links</li>
 *   <li>External HTTP/HTTPS URLs</li>
 *   <li>Process execution ({@code ProcessBuilder}, {@code Runtime.exec})</li>
 *   <li>Dynamic class loading ({@code defineClass})</li>
 *   <li>Browser/token storage paths ({@code leveldb})</li>
 *   <li>Desktop browser popups ({@code Desktop.browse}, {@code openDiscord*})</li>
 * </ul>
 */
public final class SecurityScanner {
    private SecurityScanner() {}

    public static final class Finding {
        public final String category;
        public final String severity; // high | medium | info
        public final String location; // class.method
        public final String detail;

        public Finding(String category, String severity, String location, String detail) {
            this.category = category;
            this.severity = severity;
            this.location = location;
            this.detail = detail;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("category", category);
            m.put("severity", severity);
            m.put("location", location);
            m.put("detail", detail);
            return m;
        }
    }

    private static final Pattern P_URL = Pattern.compile("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_WEBHOOK = Pattern.compile("https?://(?:ptb\\.|canary\\.)?discord(?:app)?\\.com/api/webhooks/[^\\s\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_LEVELDB = Pattern.compile("leveldb", Pattern.CASE_INSENSITIVE);

    public static List<Finding> scan(Map<String, ClassNode> classes) {
        List<Finding> findings = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                String loc = cn.name.replace('/', '.') + "." + mn.name;

                // Flag suspicious popup/ad method names
                String ml = mn.name.toLowerCase(Locale.ROOT);
                if (ml.contains("opendiscord") || ml.contains("openurlonfirstlaunch")) {
                    add(findings, seen, "Popup / Ad", "medium", loc, "Method name: " + mn.name + mn.desc);
                }

                for (AbstractInsnNode insn : mn.instructions) {
                    if (insn instanceof MethodInsnNode mi) {
                        if (mi.owner.equals("java/lang/Runtime") && mi.name.equals("exec")) {
                            add(findings, seen, "Process Exec", "high", loc, "Runtime.exec" + mi.desc);
                        } else if (mi.owner.equals("java/lang/ProcessBuilder") && mi.name.equals("start")) {
                            add(findings, seen, "Process Exec", "high", loc, "ProcessBuilder.start()");
                        } else if (mi.name.equals("defineClass") && mi.desc.contains("[B")) {
                            add(findings, seen, "Dynamic ClassLoad", "medium", loc, mi.owner.replace('/', '.') + "." + mi.name + mi.desc);
                        } else if (mi.owner.equals("java/awt/Desktop") && mi.name.equals("browse")) {
                            add(findings, seen, "Browser Popup", "info", loc, "Desktop.browse(URI)");
                        }
                    } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                        if (s.length() < 4 || s.length() > 512) continue;
                        Matcher wm = P_WEBHOOK.matcher(s);
                        if (wm.find()) {
                            add(findings, seen, "Discord Webhook", "high", loc, wm.group());
                            continue;
                        }
                        if (P_LEVELDB.matcher(s).find()) {
                            add(findings, seen, "LevelDB Access", "high", loc, trim(s));
                        }
                        Matcher um = P_URL.matcher(s);
                        while (um.find()) {
                            String url = um.group();
                            if (isBenignSchemaUrl(url)) continue;
                            String sev = url.toLowerCase(Locale.ROOT).contains("discord.gg") ? "medium" : "info";
                            add(findings, seen, "URL", sev, loc, url);
                        }
                    }
                }
            }
        }

        // Sort high -> medium -> info
        findings.sort(Comparator.comparingInt(f -> switch (f.severity) {
            case "high" -> 0;
            case "medium" -> 1;
            default -> 2;
        }));
        return findings;
    }

    private static void add(List<Finding> out, Set<String> seen, String cat, String sev, String loc, String detail) {
        String key = cat + "|" + loc + "|" + detail;
        if (seen.add(key)) {
            out.add(new Finding(cat, sev, loc, detail));
        }
    }

    private static boolean isBenignSchemaUrl(String url) {
        String l = url.toLowerCase(Locale.ROOT);
        return l.startsWith("http://www.w3.org/")
                || l.startsWith("https://www.w3.org/")
                || l.startsWith("http://xml.org/")
                || l.startsWith("http://java.sun.com/")
                || l.startsWith("http://schemas.");
    }

    private static String trim(String s) {
        return s.length() <= 120 ? s : s.substring(0, 117) + "...";
    }
}
