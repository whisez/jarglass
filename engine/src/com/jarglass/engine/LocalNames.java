package com.jarglass.engine;

import org.objectweb.asm.*;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Replaces local variable names nobody wrote: the running numbers MCP and Forge give parameters ({@code p_41432_}) and,
 * when a renamed jar still has a debug table, the shrinker's own letters. The new name comes from the variable's type.
 */
final class LocalNames extends MethodVisitor {
    private static final Pattern NUMBERED = Pattern.compile("p_(?:i?\\d+_)+");

    private record Var(String name, String desc, String sig, Label start, Label end, int index) {}

    private final boolean letters;
    private final Type[] args;
    private final int[] slots;
    private final List<Var> vars = new ArrayList<>();
    private final Map<Integer, String> parameters = new HashMap<>(); // slot -> name given in visitParameter
    private final Set<String> used = new HashSet<>();
    private int next;

    /** @param letters one- and two-letter names are the shrinker's too */
    LocalNames(MethodVisitor mv, boolean letters, int access, String desc) {
        super(Opcodes.ASM9, mv);
        this.letters = letters;
        args = Type.getArgumentTypes(desc);
        slots = new int[args.length];
        int s = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (int i = 0; i < args.length; i++) { slots[i] = s; s += args[i].getSize(); }
    }

    @Override
    public void visitParameter(String name, int access) {
        int i = next++;
        if (name != null && i < args.length && NUMBERED.matcher(name).matches()) {
            name = fresh(args[i].getDescriptor());
            parameters.put(slots[i], name);
        } else if (name != null) used.add(name);
        super.visitParameter(name, access);
    }

    @Override
    public void visitLocalVariable(String name, String desc, String sig, Label start, Label end, int index) {
        vars.add(new Var(name, desc, sig, start, end, index));
    }

    @Override
    public AnnotationVisitor visitLocalVariableAnnotation(int ref, TypePath path, Label[] start, Label[] end, int[] index, String desc, boolean visible) {
        flush();
        return super.visitLocalVariableAnnotation(ref, path, start, end, index, desc, visible);
    }

    @Override
    public void visitMaxs(int stack, int locals) {
        flush();
        super.visitMaxs(stack, locals);
    }

    private void flush() {
        boolean allShort = letters && !vars.isEmpty();
        for (Var v : vars) if (!v.name.equals("this") && !v.name.matches("[A-Za-z]{1,2}")) allShort = false;
        Set<Var> odd = new HashSet<>();
        for (Var v : vars) {
            if (NUMBERED.matcher(v.name).matches() || allShort && !v.name.equals("this")) odd.add(v);
            else used.add(v.name);
        }
        Map<String, String> given = new HashMap<>();
        for (Var v : vars) {
            String n = v.name;
            if (odd.contains(v)) {
                String p = parameters.get(v.index);
                n = given.computeIfAbsent(v.index + " " + v.name + " " + v.desc, k -> p != null && k.startsWith(v.index + " p_") ? p : fresh(v.desc));
            }
            super.visitLocalVariable(n, v.desc, v.sig, v.start, v.end, v.index);
        }
        vars.clear();
    }

    private String fresh(String desc) {
        String base = ofType(desc), n = base;
        for (int i = 2; !used.add(n); i++) n = base + i;
        return n;
    }

    static String ofType(String desc) {
        boolean array = desc.startsWith("[");
        String d = desc.substring(desc.lastIndexOf('[') + 1), n;
        switch (d) {
            case "I" -> n = "i";
            case "J" -> n = "l";
            case "F" -> n = "f";
            case "D" -> n = "d";
            case "Z" -> n = "flag";
            case "B" -> n = "b";
            case "S" -> n = "s";
            case "C" -> n = "c";
            default -> {
                String s = ObfNames.simpleOf(d.substring(1, d.length() - 1));
                n = s.isEmpty() || Character.isDigit(s.charAt(0)) ? "object" : ObfNames.lower(s);
            }
        }
        if (array) n = d.length() == 1 ? Type.getType(d).getClassName() + "s" : n.endsWith("s") ? n + "es" : n + "s";
        return Mappings.KEYWORDS.contains(n) ? n + "Value" : n;
    }
}
