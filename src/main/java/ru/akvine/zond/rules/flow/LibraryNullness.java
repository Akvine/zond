package ru.akvine.zond.rules.flow;

import org.springframework.asm.AnnotationVisitor;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.Type;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.springframework.asm.Opcodes.ASM9;

/** Контракт одного метода. Индекс -1 обозначает возвращаемое значение. */
public final class LibraryNullness {
    private static final String MARKED = "Lorg/jspecify/annotations/NullMarked;";
    private static final String UNMARKED = "Lorg/jspecify/annotations/NullUnmarked;";
    private static final String CONTRACT = "Lorg/jetbrains/annotations/Contract;";
    private static final Set<String> REQUIRED = Set.of("NotNull", "NonNull", "Nonnull", "NotBlank", "NotEmpty");
    private static final Set<String> NULLABLE = Set.of("Nullable", "CheckForNull");
    private final Set<Integer> required = new HashSet<>();
    private final Set<Integer> nullable = new HashSet<>();
    private final Set<Integer> unspecified = new HashSet<>();
    private final Type[] parameters;
    private final Type result;
    private boolean marked;
    private boolean pure;

    public LibraryNullness(boolean marked, String descriptor) {
        this.marked = marked;
        this.parameters = Type.getArgumentTypes(descriptor);
        this.result = Type.getReturnType(descriptor);
    }

    public static boolean marked(String descriptor, boolean inherited) {
        return switch (descriptor) {
            case MARKED -> true;
            case UNMARKED -> false;
            default -> inherited;
        };
    }

    /** package-info действует только внутри своего пакета. Не берём аннотацию из соседнего JAR. */
    public static boolean packageMarked(JarFile jar, String name) {
        JarEntry entry = jar.getJarEntry(name);
        if (entry == null || entry.getSize() < 0 || entry.getSize() > 128_000) {
            return false;
        }
        try {
            ClassReader reader = new ClassReader(jar.getInputStream(entry));
            if (!name.equals(reader.getClassName() + ".class")) {
                return false;
            }
            boolean[] defaultMarked = {false};
            reader.accept(new ClassVisitor(ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    defaultMarked[0] = marked(descriptor, defaultMarked[0]);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return defaultMarked[0];
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    public AnnotationVisitor annotation(String descriptor, int index) {
        String name = Type.getType(descriptor).getClassName();
        name = name.substring(name.lastIndexOf('.') + 1);
        if (index < 0) {
            marked = marked(descriptor, marked);
        }
        if (REQUIRED.contains(name)) {
            required.add(index);
            if ("Ljavax/annotation/Nonnull;".equals(descriptor) || "Ljakarta/annotation/Nonnull;".equals(descriptor)) {
                return new AnnotationVisitor(ASM9) {
                    @Override
                    public void visitEnum(String property, String type, String value) {
                        if ("when".equals(property) && !"ALWAYS".equals(value)) {
                            if ("UNKNOWN".equals(value)) {
                                unspecified.add(index);
                            } else {
                                nullable.add(index);
                            }
                        }
                    }
                };
            }
        } else if (NULLABLE.contains(name)) {
            nullable.add(index);
        } else if ("Lorg/jspecify/annotations/NullnessUnspecified;".equals(descriptor)) {
            unspecified.add(index);
        } else if (index < 0 && CONTRACT.equals(descriptor)) {
            return new AnnotationVisitor(ASM9) {
                @Override
                public void visit(String property, Object value) {
                    if ("value".equals(property) && value instanceof String contract) {
                        failures(contract);
                    } else if ("pure".equals(property) && Boolean.TRUE.equals(value)) {
                        pure = true;
                    }
                }
            };
        }
        return null;
    }

    /** Только безусловный отказ для null на одной позиции. Прочие параметры должны быть произвольными. */
    public void failures(String contract) {
        for (String clause : contract.split(";")) {
            String[] sides = clause.split("->", 2);
            if (sides.length != 2 || !sides[1].strip().equals("fail")) {
                continue;
            }
            String[] inputs = sides[0].split(",", -1);
            if (inputs.length != parameters.length) {
                continue;
            }
            int position = -1;
            for (int i = 0; i < inputs.length; i++) {
                String input = inputs[i].strip();
                if (position < 0 && input.equals("null")) {
                    position = i;
                } else if (!input.equals("_")) {
                    position = -1;
                    break;
                }
            }
            if (position >= 0) {
                required.add(position);
            }
        }
    }

    public boolean required(int index, Type type, boolean generic) {
        boolean reference = type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
        // T в @NullMarked может быть подставлен как nullable. При наличии Signature нужны явные метки.
        return reference && (required.contains(index) || marked && !generic)
                && !nullable.contains(index) && !unspecified.contains(index);
    }

    public boolean pure() {
        return pure;
    }

    public boolean nullable() {
        return nullable.contains(-1);
    }

    public boolean resultRequired(boolean generic) {
        return required(-1, result, generic);
    }

    public Set<Integer> parameters(boolean generic) {
        Set<Integer> indexes = new HashSet<>();
        for (int i = 0; i < parameters.length; i++) {
            if (required(i, parameters[i], generic)) {
                indexes.add(i);
            }
        }
        return Set.copyOf(indexes);
    }
}
