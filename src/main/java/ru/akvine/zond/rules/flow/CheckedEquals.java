package ru.akvine.zond.rules.flow;

import org.springframework.asm.Handle;
import org.springframework.asm.Label;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;

import java.util.function.Consumer;

/**
 * Подтверждает отказ equals(Object) при несовпадении типа по первой ветке байткода.
 * Разрешена только последовательность "if (!(other instanceof Owner)) return false"
 * с необязательной начальной проверкой this == other.
 * Ранний возврат true или другой путь до проверки отменяет доказательство.
 */
public final class CheckedEquals extends MethodVisitor {
    public enum Step {
        START, OTHER, IDENTITY, ONE, IDENTITY_RETURN, DIFFERENT, ARGUMENT,
        TYPE_CHECK, BRANCH, ZERO, RETURN, TARGET, CONFIRMED, UNKNOWN
    }

    private final String owner;
    private final Consumer<String> result;
    private Step step = Step.START;
    private Label accepted;

    public CheckedEquals(MethodVisitor delegate, String owner, Consumer<String> result) {
        super(Opcodes.ASM9, delegate);
        this.owner = owner;
        this.result = result;
    }

    public void advance(boolean matches, Step next) {
        if (step != Step.CONFIRMED) {
            step = matches ? next : Step.UNKNOWN;
        }
    }

    @Override
    public void visitVarInsn(int opcode, int slot) {
        if (step == Step.START && opcode == Opcodes.ALOAD && slot == 0) {
            step = Step.OTHER;
        } else if (step == Step.OTHER && slot == 1 || step == Step.TYPE_CHECK && slot == 0) {
            advance(opcode == Opcodes.ALOAD && accepted == null, Step.IDENTITY);
        } else {
            advance((step == Step.START || step == Step.ARGUMENT) && opcode == Opcodes.ALOAD && slot == 1,
                    Step.TYPE_CHECK);
        }
        super.visitVarInsn(opcode, slot);
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
        advance(step == Step.TYPE_CHECK && opcode == Opcodes.INSTANCEOF && owner.equals(type), Step.BRANCH);
        super.visitTypeInsn(opcode, type);
    }

    @Override
    public void visitJumpInsn(int opcode, Label target) {
        if (step == Step.IDENTITY) {
            advance(opcode == Opcodes.IF_ACMPNE, Step.ONE);
        } else {
            advance(step == Step.BRANCH && opcode == Opcodes.IFNE, Step.ZERO);
        }
        accepted = target;
        super.visitJumpInsn(opcode, target);
    }

    @Override
    public void visitInsn(int opcode) {
        if (step == Step.ONE) {
            advance(opcode == Opcodes.ICONST_1, Step.IDENTITY_RETURN);
        } else if (step == Step.IDENTITY_RETURN) {
            advance(opcode == Opcodes.IRETURN, Step.DIFFERENT);
        } else if (step == Step.ZERO) {
            advance(opcode == Opcodes.ICONST_0, Step.RETURN);
        } else {
            advance(step == Step.RETURN && opcode == Opcodes.IRETURN, Step.TARGET);
        }
        super.visitInsn(opcode);
    }

    @Override
    public void visitLabel(Label label) {
        if (step == Step.DIFFERENT && label == accepted) {
            step = Step.ARGUMENT;
        } else if (step == Step.TARGET && label == accepted) {
            step = Step.CONFIRMED;
        }
        super.visitLabel(label);
    }

    @Override
    public void visitEnd() {
        if (step == Step.CONFIRMED) {
            result.accept(owner);
        }
        super.visitEnd();
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        advance(false, Step.UNKNOWN);
        super.visitFieldInsn(opcode, owner, name, descriptor);
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
        advance(false, Step.UNKNOWN);
        super.visitMethodInsn(opcode, owner, name, descriptor, itf);
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
        advance(false, Step.UNKNOWN);
        super.visitIntInsn(opcode, operand);
    }

    @Override
    public void visitLdcInsn(Object value) {
        advance(false, Step.UNKNOWN);
        super.visitLdcInsn(value);
    }

    @Override
    public void visitIincInsn(int index, int increment) {
        advance(false, Step.UNKNOWN);
        super.visitIincInsn(index, increment);
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor, Handle method, Object... args) {
        advance(false, Step.UNKNOWN);
        super.visitInvokeDynamicInsn(name, descriptor, method, args);
    }

    @Override
    public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
        advance(false, Step.UNKNOWN);
        super.visitMultiANewArrayInsn(descriptor, dimensions);
    }

    @Override
    public void visitTableSwitchInsn(int min, int max, Label target, Label... labels) {
        advance(false, Step.UNKNOWN);
        super.visitTableSwitchInsn(min, max, target, labels);
    }

    @Override
    public void visitLookupSwitchInsn(Label target, int[] keys, Label[] labels) {
        advance(false, Step.UNKNOWN);
        super.visitLookupSwitchInsn(target, keys, labels);
    }
}
