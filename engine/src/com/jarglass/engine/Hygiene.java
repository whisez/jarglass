package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repairs bytecode/source artefacts that make decompiled output uncompilable even though the program is fine:
 * broken records left by obfuscators, local variable names that are not Java identifiers, and a few
 * decompiler output quirks.
 */
final class Hygiene {
    private Hygiene() {}

    static byte[] fix(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        Set<String> realBridges = realBridges(cr);
        Set<String> captured = capturedFields(cr);
        boolean isEnum = "java/lang/Enum".equals(cr.getSuperName());
        ClassWriter cw = new ClassWriter(0);
        ClassVisitor lvt = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public void visit(int version, int access, String name, String sig, String superName, String[] itf) {
                super.visit(version, unhide(access, name), name, sig, superName, itf);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String d, boolean v) {
                return validDesc(d) ? super.visitAnnotation(d, v) : null;
            }

            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                // protectors flag ordinary fields ACC_ENUM so decompilers print them as enum constants
                if (!isEnum) access &= ~Opcodes.ACC_ENUM;
                FieldVisitor fv = super.visitField(name.startsWith("this$") || name.startsWith("val$") || name.startsWith("$") || captured.contains(name) ? access : access & ~Opcodes.ACC_SYNTHETIC, name, desc, sig, value);
                return fv == null ? null : new FieldVisitor(Opcodes.ASM9, fv) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String d, boolean v) {
                        return validDesc(d) ? super.visitAnnotation(d, v) : null;
                    }
                };
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(realBridges.contains(name + desc) ? access : unhideMethod(access, name), name, desc, sig, ex);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String d, boolean v) {
                        return validDesc(d) ? super.visitAnnotation(d, v) : null;
                    }

                    @Override
                    public AnnotationVisitor visitParameterAnnotation(int parameter, String d, boolean v) {
                        return validDesc(d) ? super.visitParameterAnnotation(parameter, d, v) : null;
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int ref, TypePath path, String d, boolean v) {
                        return validDesc(d) ? super.visitTypeAnnotation(ref, path, d, v) : null;
                    }

                    @Override
                    public void visitLocalVariable(String n, String d, String s, Label start, Label end, int index) {
                        super.visitLocalVariable(validLocal(n, index), d, s, start, end, index);
                    }

                    @Override
                    public void visitParameter(String n, int access) {
                        super.visitParameter(n == null ? null : Mappings.ident(n), access);
                    }
                };
            }
        };
        if ("java/lang/Enum".equals(cr.getSuperName())) {
            ClassNode en = new ClassNode();
            cr.accept(en, 0);
            restoreEnumFlags(en);
            en.accept(lvt);
            return cw.toByteArray();
        }
        if (!"java/lang/Record".equals(cr.getSuperName())) {
            cr.accept(lvt, 0);
            return cw.toByteArray();
        }
        ClassNode cn = new ClassNode();
        cr.accept(cn, 0);
        int components = cn.recordComponents == null ? 0 : cn.recordComponents.size();
        int instanceFields = 0;
        for (FieldNode f : cn.fields) if ((f.access & Opcodes.ACC_STATIC) == 0) instanceFields++;
        if (components != instanceFields || (cn.access & Opcodes.ACC_RECORD) == 0) {
            // the Record attribute was stripped or mangled: rebuild it from the instance fields (javac's order)
            cn.access |= Opcodes.ACC_RECORD;
            cn.recordComponents = new java.util.ArrayList<>();
            for (FieldNode f : cn.fields)
                if ((f.access & Opcodes.ACC_STATIC) == 0) cn.recordComponents.add(new RecordComponentNode(f.name, f.desc, f.signature));
        }
        cn.access |= Opcodes.ACC_FINAL; // records are implicitly final ("non-sealed record" does not compile)
        cn.accept(lvt);
        return cw.toByteArray();
    }

    /**
     * Obfuscators strip ACC_ENUM/ACC_FINAL from enum constants, which makes decompilers print them as plain static
     * fields inside an enum body (does not compile). Constants are the static fields of the enum's own type that
     * the static initialiser assigns.
     */
    private static void restoreEnumFlags(ClassNode cn) {
        cn.access |= Opcodes.ACC_ENUM;
        Set<String> assigned = new HashSet<>();
        for (MethodNode m : cn.methods)
            if (m.name.equals("<clinit>"))
                for (AbstractInsnNode in : m.instructions) {
                    if (!(in instanceof FieldInsnNode f) || f.getOpcode() != Opcodes.PUTSTATIC || !f.owner.equals(cn.name)) continue;
                    // a constant is a freshly constructed instance; "DEFAULT = SURVIVAL" style aliases are not
                    AbstractInsnNode p = in.getPrevious();
                    while (p != null && p.getOpcode() < 0) p = p.getPrevious();
                    if (p instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESPECIAL && mi.name.equals("<init>")) assigned.add(f.name);
                    else if (f.desc.startsWith("[")) assigned.add(f.name);
                }
        String self = "L" + cn.name + ";";
        for (FieldNode f : cn.fields) {
            if ((f.access & Opcodes.ACC_STATIC) == 0 || !assigned.contains(f.name)) continue;
            if (f.desc.equals(self)) f.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL | Opcodes.ACC_ENUM;
            else if (f.desc.equals("[" + self)) f.access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC;
        }
    }

    /** Annotation descriptors planted to crash tools (empty, not a class type). */
    static boolean validDesc(String d) {
        return d != null && d.length() > 2 && d.charAt(0) == 'L' && d.endsWith(";");
    }

    /**
     * Protectors mark real classes/methods synthetic (or bridge) so decompilers hide them. Only what javac really
     * generates keeps the flags: lambda bodies, access$ helpers, enum $values, anonymous classes.
     */
    static int unhide(int access, String name) {
        String simple = name.substring(name.lastIndexOf('/') + 1);
        boolean anonymous = simple.matches(".*\\$\\d+");
        return anonymous ? access : access & ~Opcodes.ACC_SYNTHETIC;
    }

    static int unhideMethod(int access, String name) {
        if (name.startsWith("lambda$") || name.startsWith("access$") || name.startsWith("$")) return access;
        return access & ~(Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE);
    }

    /**
     * Fields a constructor fills before it calls super(...): the outer instance or a captured variable, whatever name an
     * obfuscator gave it. Shown as an ordinary field, the constructor argument behind it has no counterpart in source.
     */
    private static Set<String> capturedFields(ClassReader cr) {
        Set<String> out = new HashSet<>();
        ClassNode cn = new ClassNode();
        cr.accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        int want = Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC;
        for (MethodNode m : cn.methods) {
            if (!m.name.equals("<init>")) continue;
            for (AbstractInsnNode in : m.instructions) {
                int op = in.getOpcode();
                if (op >= 0 && !(in instanceof VarInsnNode) && op != Opcodes.PUTFIELD) break;
                if (in instanceof FieldInsnNode f && f.owner.equals(cn.name))
                    for (FieldNode d : cn.fields) if (d.name.equals(f.name) && d.desc.equals(f.desc) && (d.access & want) == want) out.add(d.name);
            }
        }
        return out;
    }

    /**
     * Bridges javac really generated: instance, non-private, and the body only forwards to a same-named method
     * (hiding those again avoids duplicate erasure-clashing methods). Protectors flag real code (even static
     * main methods and constructors) as bridge+synthetic so decompilers print empty classes.
     */
    private static Set<String> realBridges(ClassReader cr) {
        Set<String> out = new HashSet<>();
        ClassNode cn = new ClassNode();
        cr.accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        out.addAll(lambdaBodies(cn));
        for (MethodNode m : cn.methods) {
            if (isAccessConstructor(cn, m)) { out.add(m.name + m.desc); continue; }
            if ((m.access & Opcodes.ACC_BRIDGE) == 0 || (m.access & Opcodes.ACC_SYNTHETIC) == 0) continue;
            if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0 || m.name.startsWith("<")) continue;
            int real = 0, forwards = 0;
            for (AbstractInsnNode in : m.instructions) {
                if (in.getOpcode() < 0) continue;
                real++;
                if (in instanceof MethodInsnNode mi && mi.name.equals(m.name) && !mi.desc.equals(m.desc)) forwards++;
            }
            if (forwards == 1 && real <= 3 + 3 * Type.getArgumentTypes(m.desc).length) out.add(m.name + m.desc);
        }
        return out;
    }

    /** Renamed lambda bodies: private, synthetic, and reached only as the target of a lambda of the same class. */
    private static Set<String> lambdaBodies(ClassNode cn) {
        Set<String> used = new HashSet<>(), called = new HashSet<>(), out = new HashSet<>();
        for (MethodNode m : cn.methods)
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode mi && mi.owner.equals(cn.name)) called.add(mi.name + mi.desc);
                if (!(in instanceof InvokeDynamicInsnNode d) || !d.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory") || d.bsmArgs.length < 3) continue;
                if (d.bsmArgs[1] instanceof Handle h && h.getOwner().equals(cn.name)) used.add(h.getName() + h.getDesc());
            }
        int want = Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
        for (MethodNode m : cn.methods)
            if ((m.access & want) == want && used.contains(m.name + m.desc) && !called.contains(m.name + m.desc)) out.add(m.name + m.desc);
        return out;
    }

    /**
     * {@code Outer(args, Outer$1)}: javac (before nestmates) adds it so another class of the nest can reach a private
     * constructor. It only forwards to {@code this(args)} and drops the marker; printed, its parameter type has no
     * name in source. Anything that does more than forward is somebody's real code and is shown.
     */
    static boolean isAccessConstructor(ClassNode cn, MethodNode m) {
        String owner = cn.name;
        if (!m.name.equals("<init>") || (m.access & Opcodes.ACC_SYNTHETIC) == 0) return false;
        Type[] args = Type.getArgumentTypes(m.desc);
        if (args.length == 0 || args[args.length - 1].getSort() != Type.OBJECT) return false;
        String marker = args[args.length - 1].getInternalName();
        boolean anonymous = marker.matches(".+\\$\\d+"); // renamed ones are still listed as a class without a name
        for (InnerClassNode i : cn.innerClasses) anonymous |= i.name.equals(marker) && i.innerName == null;
        if (!anonymous) return false;
        String target = Type.getMethodDescriptor(Type.VOID_TYPE, java.util.Arrays.copyOf(args, args.length - 1));
        int expected = -1, slot = 0; // -1 = this, then each argument in order, then the call, then return
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() < 0) continue;
            if (expected < args.length - 1) {
                int load = expected < 0 ? Opcodes.ALOAD : args[expected].getOpcode(Opcodes.ILOAD);
                if (!(in instanceof VarInsnNode v) || v.getOpcode() != load || v.var != slot) return false;
                slot += expected < 0 ? 1 : args[expected].getSize();
            } else if (expected == args.length - 1) {
                if (!(in instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKESPECIAL || !mi.owner.equals(owner)
                        || !mi.name.equals("<init>") || !mi.desc.equals(target)) return false;
            } else if (expected > args.length || in.getOpcode() != Opcodes.RETURN) return false;
            expected++;
        }
        return expected == args.length + 1;
    }

    private static String validLocal(String n, int index) {
        if (n == null || n.isEmpty()) return "var" + index;
        if (n.equals("this")) return n;
        String f = Mappings.ident(n);
        return f.equals(n) ? n : "var" + index + "_" + f.replaceAll("[^A-Za-z0-9_]", "");
    }

    private static final Pattern DIAMOND_CAST = Pattern.compile("\\(([\\w.$]+)<>\\)");
    private static final Pattern ANON_IMPORT = Pattern.compile("(?m)^import (?:static )?[\\w.$]+\\.\\d[\\w$]*(?:\\.[\\w$]+)*;\\R");

    private static final Pattern ARRAY_READ_STATEMENT = Pattern.compile("(?m)^([ \\t]*)([A-Za-z_$][\\w$.]*(?:\\[[^\\[\\];=]+\\])+);[ \\t]*$");
    private static final Pattern METHOD_REF_STATEMENT = Pattern.compile("(?m)^[ \\t]*[\\w.$]+::[\\w$<>]+;[ \\t]*\\R");
    private static final Pattern CAST_STATEMENT = Pattern.compile("(?m)^[ \\t]*\\((?:[\\w.$]+)\\)[\\w.$]+;[ \\t]*\\R");
    /** "boolean_;" — a discarded (un)boxing printed as a bare name; never valid Java and has no effect. */
    private static final Pattern BARE_NAME = Pattern.compile("(?m)^[ \\t]*(?!(?:break|continue|return|yield|default)\\b)[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*;[ \\t]*\\R");
    private static final Pattern EMPTY_TYPE_ARG = Pattern.compile(",\\s*>");

    private static final Pattern SPLIT_NEW = Pattern.compile("\\b(\\w+) = new ([\\w.$]+);");
    private static final Pattern SPLIT_INIT = Pattern.compile("\\b(\\w+)\\./\\* \\$VF: Unable to resugar constructor \\*/<init>\\(");

    /**
     * Flow obfuscation separates NEW from its constructor call, which Vineflower prints as {@code X v = new X;} ...
     * {@code v.<init>(args);}. The object cannot be used before the constructor ran, so this is
     * {@code X v = null;} ... {@code v = new X(args);}.
     */
    static String resugarConstructors(String src) {
        if (src.indexOf("Unable to resugar constructor */<init>(") < 0) return src;
        java.util.TreeMap<Integer, String[]> decls = new java.util.TreeMap<>();
        java.util.regex.Matcher dm = SPLIT_NEW.matcher(src);
        while (dm.find()) decls.put(dm.start(), new String[]{dm.group(1), dm.group(2)});
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher im = SPLIT_INIT.matcher(src);
        int last = 0;
        Set<Integer> usedDecls = new HashSet<>();
        while (im.find()) {
            String name = im.group(1), type = null;
            for (Map.Entry<Integer, String[]> e : decls.headMap(im.start(), false).descendingMap().entrySet())
                if (e.getValue()[0].equals(name)) { type = e.getValue()[1]; usedDecls.add(e.getKey()); break; }
            if (type == null) {
                // anonymous class: "T v = new T() { ... };" already constructed it; drop the dangling "v.<init>();"
                int close = src.indexOf(");", im.end() - 1);
                boolean noArgs = src.startsWith(");", im.end());
                if (noArgs && Pattern.compile("\\b" + Pattern.quote(name) + " = new [\\w.$]+\\([^;]*\\{").matcher(src.substring(0, im.start())).find()) {
                    out.append(src, last, im.start());
                    last = close + 2;
                }
                continue;
            }
            out.append(src, last, im.start()).append(name).append(" = new ").append(type).append('(');
            last = im.end();
        }
        out.append(src.substring(last));
        String s = out.toString();
        if (usedDecls.isEmpty()) return s;
        // declarations: offsets are unchanged before the first replacement only, so redo them by pattern
        StringBuilder res = new StringBuilder();
        dm = SPLIT_NEW.matcher(s);
        int l2 = 0;
        while (dm.find()) {
            res.append(s, l2, dm.start()).append(dm.group(1)).append(" = null;");
            l2 = dm.end();
        }
        res.append(s.substring(l2));
        return res.toString();
    }

    /** Removes bare-name statements, but never an enum constant ("A," ... "B;" or "enum X {" / "A;"). */
    static String dropBareNames(String src) {
        java.util.regex.Matcher m = BARE_NAME.matcher(src);
        if (!m.find()) return src;
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length());
        String prev = "";
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            String t = l.trim();
            boolean bare = BARE_NAME.matcher(l + "\n").matches() && !prev.endsWith(",") && !prev.contains(" enum ")
                    && !prev.startsWith("enum ") && !prev.endsWith("(") && !prev.startsWith("@");
            if (!bare) {
                out.append(l);
                if (i < lines.length - 1) out.append('\n');
            }
            if (!t.isEmpty() && !t.startsWith("//")) prev = t;
        }
        return out.toString();
    }

    private static final Pattern BARE_FOREACH = Pattern.compile("(?m)^([ \\t]*)for \\(([A-Za-z_$][\\w$]*) : ([^\\n]+)\\) \\{[ \\t]*$");

    /**
     * Vineflower reuses an outer variable as the loop variable: {@code for (x : list) {} } is not Java. With the
     * variable's declared type it becomes {@code for (T x_ : list) { x = x_;}}.
     */
    static String fixBareForEach(String src) {
        if (src.indexOf("for (") < 0) return src;
        java.util.regex.Matcher m = BARE_FOREACH.matcher(src);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String name = m.group(2);
            String before = src.substring(0, m.start());
            java.util.regex.Matcher d = Pattern.compile("([\\w$.]+(?:<[^;=()]*>)?(?:\\[\\])*)\\s+" + Pattern.quote(name) + "\\s*[;=]").matcher(before);
            String type = null;
            while (d.find()) if (!d.group(1).equals("return") && !d.group(1).equals("new")) type = d.group(1);
            if (type == null) continue;
            out.append(src, last, m.start()).append(m.group(1)).append("for (").append(type).append(' ').append(name).append("$ : ").append(m.group(3))
                    .append(") {\n").append(m.group(1)).append("    ").append(name).append(" = ").append(name).append("$;");
            last = m.end();
        }
        if (last == 0) return src;
        out.append(src.substring(last));
        return out.toString();
    }

    private static final Pattern ITF_HEAD = Pattern.compile("(?m)^([ \\t]*)(?:public |private |protected )?(?:static )?(?:sealed |non-sealed )?(?:abstract )?interface (\\w[\\w$]*)[^{\\n]*\\{[ \\t]*$");

    /**
     * Protectors add a static initialiser and uninitialised constant pools to interfaces (top-level or nested) — legal
     * bytecode, not legal Java. The block and the fields move into a nested holder class; the interface fields read
     * from it. Interfaces are processed innermost-last so offsets stay valid.
     */
    static String fixInterfaceInitialiser(String src) {
        java.util.regex.Matcher h = ITF_HEAD.matcher(src);
        List<int[]> heads = new ArrayList<>(); // {headerEnd, indentLength}
        while (h.find()) heads.add(new int[]{h.end(), h.group(1).length()});
        for (int i = heads.size() - 1; i >= 0; i--) src = fixOneInterface(src, heads.get(i)[0], heads.get(i)[1]);
        return src;
    }

    private static String fixOneInterface(String src, int bodyStart, int indentLen) {
        int bodyOpen = src.lastIndexOf('{', bodyStart);
        int bodyEnd = matchBrace(src, bodyOpen);
        if (bodyEnd < 0) return src;
        String in = " ".repeat(indentLen + 4);
        int block = src.indexOf("\n" + in + "static {", bodyStart);
        if (block < 0 || block > bodyEnd) return src;
        int open = src.indexOf('{', block + 1);
        int close = matchBrace(src, open);
        if (close < 0 || close > bodyEnd) return src;
        String body = src.substring(open + 1, close);
        Pattern field = Pattern.compile("(?m)^" + in + "((?:public |static |final )*)([\\w$.]+(?:<[^;=()]*>)?(?:\\[\\])*) ([\\w$][\\w$]*);[ \\t]*$");
        java.util.regex.Matcher f = field.matcher(src);
        f.region(bodyStart, block);
        List<String[]> fields = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (f.find()) {
            fields.add(new String[]{f.group(2), f.group(3)});
            out.append(src, last, f.start()).append(in).append(f.group(1)).append(f.group(2)).append(' ').append(f.group(3))
                    .append(" = $Init.").append(f.group(3)).append(';');
            last = f.end();
        }
        if (fields.isEmpty()) return src;
        out.append(src, last, block);
        StringBuilder holder = new StringBuilder("\n" + in + "/** JarGlass: static initialiser of the interface (not expressible in Java source). */\n"
                + in + "final class $Init {\n");
        for (String[] fd : fields) holder.append(in).append("    static ").append(fd[0]).append(' ').append(fd[1]).append(";\n");
        holder.append('\n').append(in).append("    static {");
        for (String line : body.split("\n", -1)) holder.append(line.isEmpty() ? "" : "    ").append(line).append('\n');
        holder.setLength(holder.length() - 1);
        holder.append(in).append("}\n").append(in).append('}');
        out.append(holder);
        out.append(src.substring(close + 1));
        return out.toString();
    }

    /** Index of the brace closing the one at {@code open}, skipping strings, chars and comments; -1 if none. */
    static int matchBrace(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'') {
                boolean text = s.startsWith("\"\"\"", i);
                if (text) { int e = s.indexOf("\"\"\"", i + 3); if (e < 0) return -1; i = e + 2; continue; }
                for (i++; i < s.length() && s.charAt(i) != c; i++) if (s.charAt(i) == '\\') i++;
                continue;
            }
            if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') { i = s.indexOf('\n', i); if (i < 0) return -1; continue; }
            if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') { i = s.indexOf("*/", i + 2); if (i < 0) return -1; i++; continue; }
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i;
        }
        return -1;
    }

    private static final Pattern PKG_INFO_DECL = Pattern.compile(
            "(?:public\\s+)?(?:abstract\\s+)?(?:interface|class)\\s+package-info\\b");
    private static final Pattern PACKAGE_LINE = Pattern.compile("(?m)^package\\s+[\\w.$]+;");

    /**
     * {@code package-info.class} is a synthetic marker the JVM uses to hold package-level annotations; it is
     * not a real type. Decompilers emit it literally as {@code interface package-info { }} (an illegal
     * identifier — hyphens are not legal in a Java name) with its annotation left attached to the bogus type
     * instead of the package statement. Rewritten here into the only form that is actually valid:
     * {@code @Annotation\npackage foo.bar;}, no type declaration at all.
     */
    static String fixPackageInfo(String src) {
        if (!src.contains("package-info")) return src;
        Matcher decl = PKG_INFO_DECL.matcher(src);
        if (!decl.find()) return src;
        int typeStart = decl.start();
        int braceOpen = src.indexOf('{', decl.end());
        if (braceOpen < 0) return src;
        int braceClose = matchBrace(src, braceOpen);
        if (braceClose < 0) return src;
        // walk the lines directly above the type backwards (bounded: array of fixed size, no re-scanning of src)
        // collecting contiguous blank/annotation lines, so an annotation glued to the bogus type can be moved
        String[] headLines = src.substring(0, typeStart).split("\n", -1);
        int cut = headLines.length;
        for (int i = headLines.length - 1; i >= 0; i--) {
            String t = headLines[i].trim();
            if (t.isEmpty() || t.startsWith("@")) { cut = i; continue; }
            break;
        }
        StringBuilder annosB = new StringBuilder();
        for (int i = cut; i < headLines.length; i++) {
            String t = headLines[i].trim();
            if (!t.isEmpty()) annosB.append(t).append('\n');
        }
        String annos = annosB.toString().trim();
        String body = (String.join("\n", java.util.Arrays.asList(headLines).subList(0, cut)).trim()
                + "\n" + src.substring(braceClose + 1)).trim();
        Matcher pkg = PACKAGE_LINE.matcher(body);
        if (!annos.isEmpty() && pkg.find()) body = body.substring(0, pkg.start()) + annos + "\n" + body.substring(pkg.start());
        String result = body.replaceAll("\n{3,}", "\n\n").trim() + "\n";
        // belt-and-suspenders: if this rewrite somehow produced something that still doesn't parse, keep the
        // (also broken, but at least unchanged and reported) original rather than risk a worse result
        return SourceValidationEngine.parsesCleanly(result) ? result : src;
    }

    /** Source-level fixes for decompiler output quirks. */
    static String source(String src) {
        src = fixPackageInfo(src);
        if (src.indexOf("interface ") >= 0 && src.indexOf("    static {") >= 0) src = fixInterfaceInitialiser(src);
        src = fixBareForEach(src);
        src = resugarConstructors(src);
        if (src.indexOf(")") >= 0) src = CAST_STATEMENT.matcher(src).replaceAll("");      // "(Integer)x;" leftovers
        src = dropBareNames(src);
        // "Foo::bar;" — a discarded method reference: creating it has no effect and the statement is not Java
        if (src.indexOf("::") >= 0) src = METHOD_REF_STATEMENT.matcher(src).replaceAll("");
        // "args[0];" — a discarded array read (it may still throw, so it stays, as a declaration)
        if (src.indexOf("];") >= 0) {
            java.util.regex.Matcher m = ARRAY_READ_STATEMENT.matcher(src);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            while (m.find()) m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(1) + "Object unused" + (n++) + " = " + m.group(2) + ";"));
            m.appendTail(sb);
            src = sb.toString();
        }
        if (src.indexOf(", >") >= 0) src = EMPTY_TYPE_ARG.matcher(src).replaceAll(", ?>"); // Function<A, > -> Function<A, ?>
        if (src.indexOf("<>)") >= 0) src = DIAMOND_CAST.matcher(src).replaceAll("($1)");
        if (src.indexOf("import ") >= 0) src = ANON_IMPORT.matcher(src).replaceAll("");
        return src;
    }
}
