package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bytecode-level renaming of runtime Minecraft names (+ mixin selector strings via refmaps). */
public final class JarRemapper {
    private final Mappings m;
    private final Map<String, Map<String, String>> refmap;
    private final Remapper remapper;
    /** {@link Mappings#nameless} under the new names, both ways. */
    private final Map<String, String> hosts = new HashMap<>();
    private final Map<String, List<String>> parts = new HashMap<>();

    public JarRemapper(Mappings m, Map<String, Map<String, String>> refmap) {
        this.m = m;
        this.refmap = refmap;
        m.nameless.forEach((in, out) -> {
            hosts.put(m.mapClass(in), m.mapClass(out));
            parts.computeIfAbsent(m.mapClass(out), k -> new ArrayList<>()).add(m.mapClass(in));
        });
        parts.values().forEach(java.util.Collections::sort);
        this.remapper = new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String internalName) {
                return m.mapClass(internalName);
            }

            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
                return m.resolveMethod(owner, name, descriptor);
            }

            @Override
            public String mapInvokeDynamicMethodName(String name, String descriptor) {
                return m.mapMethod(name);
            }

            @Override
            public String mapInvokeDynamicMethodName(String name, String descriptor, Handle bsm, Object... bsmArgs) {
                // lambdas / method references: the implemented method belongs to the functional interface
                if (bsm != null && "java/lang/invoke/LambdaMetafactory".equals(bsm.getOwner()) && bsmArgs.length > 0
                        && bsmArgs[0] instanceof Type sam && Type.getReturnType(descriptor).getSort() == Type.OBJECT) {
                    return m.resolveMethod(Type.getReturnType(descriptor).getInternalName(), name, sam.getDescriptor());
                }
                return m.mapMethod(name);
            }

            @Override
            public String mapFieldName(String owner, String name, String descriptor) {
                return m.resolveField(owner, name, descriptor);
            }

            @Override
            public String mapRecordComponentName(String owner, String name, String descriptor) {
                return m.resolveField(owner, name, descriptor);
            }

            @Override
            public String mapAnnotationAttributeName(String descriptor, String name) {
                String owner = Type.getType(descriptor).getInternalName();
                ClassInfo ci = m.pool == null ? null : m.pool.get(owner);
                if (ci != null) for (ClassInfo.Member a : ci.methods) if (a.name.equals(name) && a.desc.startsWith("()")) return m.resolveMethod(owner, name, a.desc);
                return m.mapMethod(name);
            }

            @Override
            public String mapInnerClassName(String name, String ownerName, String innerName) {
                if (innerName == null || map(name).equals(name)) return super.mapInnerClassName(name, ownerName, innerName);
                String simple = ObfNames.simpleOf(map(name));
                return simple.isEmpty() || Character.isDigit(simple.charAt(0)) ? super.mapInnerClassName(name, ownerName, innerName) : simple;
            }
        };
    }

    public byte[] remap(byte[] classBytes) {
        ClassReader cr = new ClassReader(classBytes);
        String originalName = cr.getClassName();
        Map<String, String> classRefmap = refmap == null ? null : refmap.get(originalName);
        try {
            ClassWriter cw = new ClassWriter(0);
            cr.accept(new ClassRemapper(new StringFixer(cw, classRefmap), remapper), 0);
            return cw.toByteArray();
        } catch (RuntimeException poisoned) {
            // protectors plant malformed debug attributes (empty descriptors, junk local variables) to crash tools;
            // without them the class is still complete
            try {
                ClassWriter cw = new ClassWriter(0);
                cr.accept(new ClassRemapper(new StringFixer(cw, classRefmap), remapper), ClassReader.SKIP_DEBUG);
                return cw.toByteArray();
            } catch (RuntimeException poisonedFrames) {
                ClassWriter cw = new ClassWriter(0);
                cr.accept(new ClassRemapper(new StringFixer(cw, classRefmap), remapper),
                        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                return cw.toByteArray();
            }
        }
    }

    /** Rewrites annotation string values (mixin targets, @At targets, @Shadow aliases ...). */
    private final class StringFixer extends ClassVisitor {
        private final Map<String, String> ref;

        private final Set<String> listed = new HashSet<>();
        private String name, host;

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.name = name;
            host = hosts.get(name);
            super.visit(version, access, name, signature, superName, interfaces);
            if (host != null) super.visitOuterClass(host, null, null);
        }

        @Override
        public void visitOuterClass(String owner, String method, String descriptor) {
            if (host == null) super.visitOuterClass(owner, method, descriptor);
        }

        @Override
        public void visitInnerClass(String name, String outer, String inner, int access) {
            listed.add(name);
            super.visitInnerClass(name, outer, inner, access);
        }

        /** The shrinker threw away which class belonged to which; decompilers go by this table. */
        @Override
        public void visitEnd() {
            if (host != null && !listed.contains(name)) super.visitInnerClass(name, null, null, Opcodes.ACC_STATIC);
            for (String i : parts.getOrDefault(name, List.of())) if (!listed.contains(i)) super.visitInnerClass(i, null, null, Opcodes.ACC_STATIC);
            super.visitEnd();
        }

        StringFixer(ClassVisitor cv, Map<String, String> ref) {
            super(Opcodes.ASM9, cv);
            this.ref = ref;
        }

        String fix(String s) {
            if (ref != null) {
                String target = ref.get(s);
                if (target != null) return shape(s, m.remapString(target));
            }
            return m.remapString(s);
        }

        AnnotationVisitor wrap(AnnotationVisitor av) {
            if (av == null) return null;
            return new AnnotationVisitor(Opcodes.ASM9, av) {
                @Override
                public void visit(String name, Object value) {
                    super.visit(name, value instanceof String s ? fix(s) : value);
                }

                @Override
                public AnnotationVisitor visitAnnotation(String name, String descriptor) {
                    return wrap(super.visitAnnotation(name, descriptor));
                }

                @Override
                public AnnotationVisitor visitArray(String name) {
                    return wrap(super.visitArray(name));
                }
            };
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return wrap(super.visitAnnotation(descriptor, visible));
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            return wrap(super.visitTypeAnnotation(typeRef, typePath, descriptor, visible));
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            FieldVisitor fv = super.visitField(access, name, descriptor, signature, value);
            if (fv == null) return null;
            return new FieldVisitor(Opcodes.ASM9, fv) {
                @Override
                public AnnotationVisitor visitAnnotation(String d, boolean v) {
                    return wrap(super.visitAnnotation(d, v));
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
            if (mv == null) return null;
            mv = new LocalNames(mv, m.renamed, access, descriptor);
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public AnnotationVisitor visitAnnotation(String d, boolean v) {
                    return wrap(super.visitAnnotation(d, v));
                }

                @Override
                public AnnotationVisitor visitParameterAnnotation(int parameter, String d, boolean v) {
                    return wrap(super.visitParameterAnnotation(parameter, d, v));
                }

                @Override
                public AnnotationVisitor visitAnnotationDefault() {
                    return wrap(super.visitAnnotationDefault());
                }
            };
        }
    }

    /** Keeps the selector in the same "shape" the developer wrote (bare name vs. full selector). */
    static String shape(String key, String target) {
        boolean bare = key.indexOf('(') < 0 && key.indexOf(';') < 0 && key.indexOf(':') < 0
                && key.indexOf('/') < 0 && key.indexOf('.') < 0;
        if (bare) {
            String t = target;
            int semi = t.indexOf(';');
            if (t.startsWith("L") && semi > 0) t = t.substring(semi + 1);
            int p = t.indexOf('(');
            if (p >= 0) t = t.substring(0, p);
            p = t.indexOf(':');
            if (p >= 0) t = t.substring(0, p);
            return t.isEmpty() ? key : t;
        }
        if (key.indexOf('/') < 0 && key.indexOf('.') > 0 && target.indexOf('/') > 0 && target.indexOf(';') < 0)
            return target.replace('/', '.');
        return target;
    }
}
