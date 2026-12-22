package com.jarglass.engine;

import org.objectweb.asm.*;

import java.util.*;

/** Light structural summary of a class (no method bodies kept). */
final class ClassInfo {
    static final class Member {
        final String name, desc;
        final int access;

        Member(String name, String desc, int access) {
            this.name = name;
            this.desc = desc;
            this.access = access;
        }

        boolean isStatic() { return (access & Opcodes.ACC_STATIC) != 0; }
        boolean isPrivate() { return (access & Opcodes.ACC_PRIVATE) != 0; }
    }

    String name, superName;
    String[] interfaces = new String[0];
    int access;
    boolean generic; // has type parameters or generic super types
    final List<Member> fields = new ArrayList<>();
    final List<Member> methods = new ArrayList<>();
    final Set<String> strings = new HashSet<>();
    final List<String> innerClasses = new ArrayList<>(); // direct inner classes, attribute order
    String outerClass;

    boolean isInterface() { return (access & Opcodes.ACC_INTERFACE) != 0; }

    /** Methods that can be renamed (no constructors / static initialisers). */
    List<Member> renamable() {
        List<Member> l = new ArrayList<>();
        for (Member m : methods) if (!m.name.startsWith("<")) l.add(m);
        return l;
    }

    Member method(String name, String desc) {
        for (Member m : methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }

    boolean hasField(String name) {
        for (Member f : fields) if (f.name.equals(name)) return true;
        return false;
    }

    boolean hasField(String name, String desc) {
        for (Member f : fields) if (f.name.equals(name) && f.desc.equals(desc)) return true;
        return false;
    }

    static ClassInfo read(byte[] bytes) {
        ClassInfo ci = new ClassInfo();
        ClassReader cr = new ClassReader(bytes);
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                ci.generic = signature != null;
                ci.name = name;
                ci.superName = superName;
                ci.access = access;
                if (interfaces != null) ci.interfaces = interfaces;
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (ci.name.equals(outerName)) ci.innerClasses.add(name);
                if (ci.name.equals(name) && outerName != null) ci.outerClass = outerName;
            }

            @Override
            public void visitNestHost(String nestHost) {
                if (ci.outerClass == null) ci.outerClass = nestHost;
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                ci.fields.add(new Member(name, descriptor, access));
                if (value instanceof String s && s.length() >= 4) ci.strings.add(s);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                ci.methods.add(new Member(name, descriptor, access));
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof String s && s.length() >= 4 && s.length() < 300) ci.strings.add(s);
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        return ci;
    }
}
