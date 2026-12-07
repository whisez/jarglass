package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.Printer;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceClassVisitor;
import org.objectweb.asm.util.TraceMethodVisitor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A structured, read-only bytecode view of one class: fields, methods (with their access flags, descriptor,
 * exceptions, local variables where debug info survived, exception table and a human-readable instruction
 * listing), class/field/method annotations, and the distinct invokedynamic bootstrap methods it references.
 * Everything here is derived straight from the class file with ASM; nothing is inferred or guessed.
 */
public final class BytecodeInspector {
    private BytecodeInspector() {}

    public static final class AnnotationInfo {
        public String type;
        public String values; // "key1=v1, key2=v2" — a short, human-readable summary, not a full structured dump
    }

    public static final class FieldInfo {
        public String name, desc, signature, access;
        public String value; // the constant value, if any, as text
        public List<AnnotationInfo> annotations = new ArrayList<>();
    }

    public static final class TryCatchInfo {
        public String type; // null -> "any" (finally)
    }

    public static final class LocalVarInfo {
        public String name, desc;
        public int index;
    }

    public static final class MethodInfo {
        public String name, desc, signature, access;
        public List<String> exceptions = new ArrayList<>();
        public List<AnnotationInfo> annotations = new ArrayList<>();
        public List<LocalVarInfo> locals = new ArrayList<>();
        public List<TryCatchInfo> tryCatches = new ArrayList<>();
        public int instructionCount;
        public int maxStack, maxLocals;
        public boolean hasDebugInfo;
        public String listing; // this method's instructions, ASM Textifier format
    }

    public static final class BootstrapMethodInfo {
        public String owner, name, desc;
        public List<String> args = new ArrayList<>();
    }

    public static final class Report {
        public String name, superName, signature, access;
        public List<String> interfaces = new ArrayList<>();
        public List<AnnotationInfo> annotations = new ArrayList<>();
        public List<FieldInfo> fields = new ArrayList<>();
        public List<MethodInfo> methods = new ArrayList<>();
        public List<BootstrapMethodInfo> bootstrapMethods = new ArrayList<>();
        public int classFileSize;
        public String fullListing; // whole-class ASM Textifier dump
    }

    public static Report inspect(byte[] bytes) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, 0);
        Report r = new Report();
        r.name = cn.name;
        r.superName = cn.superName;
        r.signature = cn.signature;
        r.access = accessLabel(cn.access, Kind.CLASS, false);
        r.classFileSize = bytes.length;
        if (cn.interfaces != null) r.interfaces.addAll(cn.interfaces);
        addAnnotations(r.annotations, cn.visibleAnnotations);
        addAnnotations(r.annotations, cn.invisibleAnnotations);

        if (cn.fields != null) for (FieldNode fn : cn.fields) {
            FieldInfo fi = new FieldInfo();
            fi.name = fn.name;
            fi.desc = fn.desc;
            fi.signature = fn.signature;
            fi.access = accessLabel(fn.access, Kind.FIELD, false);
            fi.value = fn.value == null ? null : valueText(fn.value);
            addAnnotations(fi.annotations, fn.visibleAnnotations);
            addAnnotations(fi.annotations, fn.invisibleAnnotations);
            r.fields.add(fi);
        }

        Set<String> bootstraps = new LinkedHashSet<>();
        if (cn.methods != null) for (MethodNode mn : cn.methods) {
            MethodInfo mi = new MethodInfo();
            mi.name = mn.name;
            mi.desc = mn.desc;
            mi.signature = mn.signature;
            mi.access = accessLabel(mn.access, Kind.METHOD, (mn.access & Opcodes.ACC_ABSTRACT) != 0);
            if (mn.exceptions != null) mi.exceptions.addAll(mn.exceptions);
            addAnnotations(mi.annotations, mn.visibleAnnotations);
            addAnnotations(mi.annotations, mn.invisibleAnnotations);
            mi.maxStack = mn.maxStack;
            mi.maxLocals = mn.maxLocals;
            if (mn.localVariables != null) for (LocalVariableNode lv : mn.localVariables) {
                if ("this".equals(lv.name)) continue;
                LocalVarInfo li = new LocalVarInfo();
                li.name = lv.name;
                li.desc = lv.desc;
                li.index = lv.index;
                mi.locals.add(li);
            }
            mi.hasDebugInfo = !mi.locals.isEmpty();
            if (mn.tryCatchBlocks != null) for (TryCatchBlockNode tc : mn.tryCatchBlocks) {
                TryCatchInfo ti = new TryCatchInfo();
                ti.type = tc.type; // null = catches everything (finally block)
                mi.tryCatches.add(ti);
            }
            if (mn.instructions != null) {
                mi.instructionCount = mn.instructions.size();
                for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof InvokeDynamicInsnNode indy) {
                        Handle h = indy.bsm;
                        if (h != null) bootstraps.add(h.getOwner() + "." + h.getName() + h.getDesc());
                    }
                }
            }
            mi.listing = methodListing(mn);
            r.methods.add(mi);
        }
        for (String b : bootstraps) {
            int dot = b.lastIndexOf('.');
            int paren = b.indexOf('(', dot);
            BootstrapMethodInfo bi = new BootstrapMethodInfo();
            bi.owner = b.substring(0, dot);
            bi.name = b.substring(dot + 1, paren);
            bi.desc = b.substring(paren);
            r.bootstrapMethods.add(bi);
        }

        StringWriter sw = new StringWriter();
        try {
            new ClassReader(bytes).accept(new TraceClassVisitor(new PrintWriter(sw)), 0);
        } catch (Throwable ex) {
            sw.getBuffer().append("(tam liste üretilemedi: ").append(String.valueOf(ex)).append(")");
        }
        r.fullListing = sw.toString();
        return r;
    }

    private static String methodListing(MethodNode mn) {
        try {
            Textifier tex = new Textifier();
            Printer methodPrinter = tex.visitMethod(mn.access, mn.name, mn.desc, mn.signature,
                    mn.exceptions == null ? null : mn.exceptions.toArray(new String[0]));
            mn.accept(new TraceMethodVisitor(methodPrinter));
            StringWriter sw = new StringWriter();
            tex.print(new PrintWriter(sw));
            return sw.toString();
        } catch (Throwable ex) {
            return "(liste üretilemedi: " + ex + ")";
        }
    }

    private static String valueText(Object v) {
        if (v instanceof String s) return "\"" + (s.length() > 200 ? s.substring(0, 200) + "…" : s) + "\"";
        return String.valueOf(v);
    }

    private static void addAnnotations(List<AnnotationInfo> out, List<AnnotationNode> list) {
        if (list == null) return;
        for (AnnotationNode an : list) {
            AnnotationInfo ai = new AnnotationInfo();
            ai.type = Type.getType(an.desc).getClassName();
            StringBuilder sb = new StringBuilder();
            if (an.values != null) {
                for (int i = 0; i + 1 < an.values.size(); i += 2) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(an.values.get(i)).append('=').append(String.valueOf(an.values.get(i + 1)));
                }
            }
            ai.values = sb.toString();
            out.add(ai);
        }
    }

    private enum Kind { CLASS, FIELD, METHOD }

    /**
     * Several access-flag bits are reused with unrelated meanings depending on what they describe: 0x0020 is
     * ACC_SUPER on a class (set on nearly every class since Java 1.0.2) but ACC_SYNCHRONIZED on a method;
     * 0x0040 is ACC_VOLATILE on a field but ACC_BRIDGE on a method; 0x0080 is ACC_TRANSIENT on a field but
     * ACC_VARARGS on a method. Mixing those up would print nonsense like "synchronized" on every class or
     * "bridge" on a volatile field, so each kind only looks at the bits that are actually meaningful for it.
     */
    private static String accessLabel(int access, Kind kind, boolean forceAbstract) {
        List<String> parts = new ArrayList<>();
        if ((access & Opcodes.ACC_PUBLIC) != 0) parts.add("public");
        else if ((access & Opcodes.ACC_PROTECTED) != 0) parts.add("protected");
        else if ((access & Opcodes.ACC_PRIVATE) != 0) parts.add("private");
        if ((access & Opcodes.ACC_STATIC) != 0) parts.add("static");
        if ((access & Opcodes.ACC_FINAL) != 0) parts.add("final");
        if (forceAbstract || ((access & Opcodes.ACC_ABSTRACT) != 0 && (access & Opcodes.ACC_INTERFACE) == 0)) parts.add("abstract");
        if ((access & Opcodes.ACC_SYNTHETIC) != 0) parts.add("synthetic");
        switch (kind) {
            case CLASS -> {
                if ((access & Opcodes.ACC_ANNOTATION) != 0) parts.add("annotation");
                else if ((access & Opcodes.ACC_ENUM) != 0) parts.add("enum");
                else if ((access & Opcodes.ACC_RECORD) != 0) parts.add("record");
                else if ((access & Opcodes.ACC_INTERFACE) != 0) parts.add("interface");
                else parts.add("class");
            }
            case FIELD -> {
                if ((access & Opcodes.ACC_VOLATILE) != 0) parts.add("volatile");
                if ((access & Opcodes.ACC_TRANSIENT) != 0) parts.add("transient");
                if ((access & Opcodes.ACC_ENUM) != 0) parts.add("enum-constant");
            }
            case METHOD -> {
                if ((access & Opcodes.ACC_SYNCHRONIZED) != 0) parts.add("synchronized");
                if ((access & Opcodes.ACC_BRIDGE) != 0) parts.add("bridge");
                if ((access & Opcodes.ACC_NATIVE) != 0) parts.add("native");
                if ((access & Opcodes.ACC_VARARGS) != 0) parts.add("varargs");
            }
        }
        return String.join(" ", parts);
    }
}
