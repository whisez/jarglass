package com.jarglass.engine;

import org.objectweb.asm.*;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Suggests readable names for obfuscated fields from how they are used:
 * <ul>
 *   <li>a field assigned the result of a call that received a short string literal is named after it
 *       ({@code L_0 = Setting.create(this, "aim-range", ...)} → {@code aimRange});</li>
 *   <li>an Object-typed field (types erased by the obfuscator) is named after the type it is cast to when read
 *       ({@code (LocalPlayer) this.T_4} → {@code localPlayer}).</li>
 * </ul>
 * Only names that look machine-generated are touched; existing names in the class are never shadowed.
 */
final class SmartNames {
    private SmartNames() {}

    static final Pattern OBFUSCATED = Pattern.compile("[A-Za-z]{1,2}(_\\d+)?|[A-Za-z]{1,2}\\d{1,3}|_+\\d*");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z][A-Za-z0-9 _-]{1,28}");

    /** @return "owner name" -> new name */
    static Map<String, String> suggest(Map<String, byte[]> classes, Mappings m) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            try {
                suggest(e.getValue(), m, out);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void suggest(byte[] bytes, Mappings mappings, Map<String, String> out) {
        ClassReader cr = new ClassReader(bytes);
        String self = cr.getClassName();
        boolean isEnum = "java/lang/Enum".equals(cr.getSuperName());
        Map<String, String> fieldDesc = new LinkedHashMap<>();
        Set<String> taken = new HashSet<>();
        Map<String, String> fromLabel = new HashMap<>();
        Map<String, Map<String, Integer>> casts = new HashMap<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                fieldDesc.put(name, desc);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                taken.add(mappings.resolveMethod(self, name, desc));
                return new MethodVisitor(Opcodes.ASM9) {
                    String label;   // last short string literal since the previous field store
                    String read;    // Object-typed own field just read

                    @Override public void visitLdcInsn(Object v) {
                        if (v instanceof String s && LABEL.matcher(s).matches() && label == null) label = s;
                        read = null;
                    }

                    @Override public void visitFieldInsn(int op, String owner, String fname, String fdesc) {
                        read = null;
                        if (!owner.equals(self)) return;
                        if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC) {
                            if (label != null) fromLabel.putIfAbsent(fname, label);
                            label = null;
                        } else if (fdesc.equals("Ljava/lang/Object;")) read = fname;
                    }

                    @Override public void visitTypeInsn(int op, String type) {
                        if (op == Opcodes.CHECKCAST && read != null) casts.computeIfAbsent(read, k -> new HashMap<>()).merge(type, 1, Integer::sum);
                        read = null;
                    }

                    @Override public void visitInsn(int op) {
                        read = null;
                        if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN || op == Opcodes.POP) label = null;
                    }

                    @Override public void visitMethodInsn(int op, String o, String n, String d, boolean i) { read = null; }
                    @Override public void visitVarInsn(int op, int v) { read = null; }
                    @Override public void visitJumpInsn(int op, Label l) { read = null; label = null; }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        for (String f : fieldDesc.keySet()) taken.add(mappings.resolveField(self, f));
        // "x" or "id" in a class that is otherwise readable is what its author called it
        long odd = fieldDesc.keySet().stream().filter(f -> ObfNames.shape(f) && !ObfNames.COMMON.contains(f)).count();
        boolean shrunk = ObfNames.shape(ObfNames.simpleOf(self)) || odd > 0 && odd * 2 >= fieldDesc.size();
        for (Map.Entry<String, String> f : fieldDesc.entrySet()) {
            String current = mappings.resolveField(self, f.getKey());
            if (!OBFUSCATED.matcher(current).matches() || !shrunk && ObfNames.COMMON.contains(current)) continue;
            String base = null;
            String label = fromLabel.get(f.getKey());
            // the text given to an enum constant is its real name: name() and valueOf() depend on it
            if (label != null) base = isEnum && f.getValue().equals("L" + self + ";") && label.matches("[A-Za-z_][A-Za-z0-9_]*") ? label : camel(label);
            if (base == null && casts.containsKey(f.getKey())) {
                String type = casts.get(f.getKey()).entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
                if (type.startsWith("java/") || type.startsWith("[")) continue; // "integer", "string" say nothing
                String mapped = mappings.mapClass(type);
                String simple = mapped.substring(Math.max(mapped.lastIndexOf('/'), mapped.lastIndexOf('$')) + 1);
                if (!OBFUSCATED.matcher(simple).matches() && !simple.matches("class\\d+")) base = lower(simple);
            }
            if (base == null || base.isEmpty()) continue;
            base = Mappings.ident(base);
            String name = base;
            for (int i = 2; taken.contains(name); i++) name = base + i;
            taken.add(name);
            out.put(self + " " + f.getKey(), name);
        }
    }

    static String camel(String s) {
        String[] parts = s.trim().split("[^A-Za-z0-9]+");
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (b.length() == 0) b.append(Character.toLowerCase(p.charAt(0))).append(p.substring(1));
            else b.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        String r = b.toString();
        if (r.length() > 1 && r.substring(1).equals(r.substring(1).toUpperCase(Locale.ROOT)) && s.equals(s.toUpperCase(Locale.ROOT))) { // "AIM RANGE"
            b.setLength(0);
            for (String p : parts) if (!p.isEmpty()) b.append(b.length() == 0 ? p.toLowerCase(Locale.ROOT) : p.charAt(0) + p.substring(1).toLowerCase(Locale.ROOT));
            r = b.toString();
        }
        return r.isEmpty() || !Character.isJavaIdentifierStart(r.charAt(0)) ? null : r;
    }

    private static String lower(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}
