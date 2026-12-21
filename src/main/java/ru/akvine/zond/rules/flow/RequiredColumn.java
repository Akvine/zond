package ru.akvine.zond.rules.flow;

import org.springframework.asm.AnnotationVisitor;
import org.springframework.asm.FieldVisitor;
import org.springframework.asm.Opcodes;

import java.util.Set;

/** Для загруженной сущности сверяем ограничение схемы и контракт Bean Validation. */
public final class RequiredColumn extends FieldVisitor {
    private final String field;
    private final Set<String> required;
    private boolean nonNull;
    private boolean mandatory;

    public RequiredColumn(String field, Set<String> required) {
        super(Opcodes.ASM9);
        this.field = field;
        this.required = required;
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        if (descriptor.equals("Ljavax/validation/constraints/NotNull;")
                || descriptor.equals("Ljakarta/validation/constraints/NotNull;")) {
            nonNull = true;
        }
        if (!descriptor.equals("Ljavax/persistence/Column;") && !descriptor.equals("Ljakarta/persistence/Column;")) {
            return null;
        }
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String name, Object value) {
                if (name.equals("nullable")) {
                    mandatory = Boolean.FALSE.equals(value);
                }
            }
        };
    }

    @Override
    public void visitEnd() {
        if (mandatory && nonNull) {
            required.add(field);
        }
    }
}
