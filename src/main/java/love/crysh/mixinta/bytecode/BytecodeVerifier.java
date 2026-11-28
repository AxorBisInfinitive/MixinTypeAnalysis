package love.crysh.mixinta.bytecode;

import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.constant.ClassDesc;
import java.util.List;

/** 使用阶段层次验证字节码及对象初始化状态，验证过程不定义业务类。 */
public final class BytecodeVerifier {
    private BytecodeVerifier() { }

    public static List<String> verifyMethod(ClassNode owner, MethodNode method, ClassHierarchy hierarchy, boolean recomputeFrames) {
        ClassWriter writer = recomputeFrames ? hierarchy.writer() : new ClassWriter(0);
        owner.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return method.name.equals(name) && method.desc.equals(descriptor)
                        ? super.visitMethod(access, name, descriptor, signature, exceptions) : null;
            }
        });
        return verify(writer.toByteArray(), hierarchy);
    }

    public static List<String> verify(byte[] bytes, ClassHierarchy hierarchy) {
        IllegalArgumentException[] missing = {null};
        ClassHierarchyResolver resolver = type -> {
            try {
                ClassNode node = hierarchy.get(Type.getType(type.descriptorString()).getInternalName());
                return (node.access & Opcodes.ACC_INTERFACE) != 0 ? ClassHierarchyResolver.ClassHierarchyInfo.ofInterface()
                        : ClassHierarchyResolver.ClassHierarchyInfo.ofClass(node.superName == null ? null
                                : ClassDesc.ofDescriptor("L" + node.superName + ";"));
            } catch (IllegalArgumentException failure) {
                if (missing[0] == null) missing[0] = failure;
                throw failure;
            }
        };
        List<VerifyError> errors = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver)).verify(bytes);
        if (missing[0] != null) throw missing[0];
        return errors.stream().map(Throwable::getMessage).toList();
    }
}
