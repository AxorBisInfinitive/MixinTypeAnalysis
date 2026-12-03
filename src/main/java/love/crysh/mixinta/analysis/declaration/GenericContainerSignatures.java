package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SignatureRemapper;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.signature.SignatureWriter;

import java.util.List;
import java.util.Map;

/** 解析和重建首版支持的单参数容器方法签名。 */
public final class GenericContainerSignatures {
    public record Container(String owner, Type element) { }
    public record ElementChange(int parameter, String owner, int argument, List<Integer> typePath,
            Type original, Type replacement) {
        public ElementChange { typePath = List.copyOf(typePath); }
    }

    public static final class SignatureUnavailableException extends IllegalArgumentException {
        private final SignatureSide side;

        public SignatureUnavailableException(String message) {
            this(null, message, null);
        }

        public SignatureUnavailableException(String message, Throwable cause) {
            this(null, message, cause);
        }

        public SignatureUnavailableException(SignatureSide side, String message, Throwable cause) {
            super(message, cause);
            this.side = side;
        }

        public SignatureSide side() {
            return side;
        }
    }

    public enum SignatureSide {
        ORIGINAL_TARGET,
        FROZEN_MIXIN_IMPLEMENTATION
    }

    private GenericContainerSignatures() { }

    public static Container returnedElement(String signature, Type erasedReturn) {
        if (signature == null) {
            throw new SignatureUnavailableException("Generic return signature is missing");
        }
        if (erasedReturn.getSort() != Type.OBJECT) {
            throw new IllegalArgumentException("Return container migration requires an object return type");
        }
        TypeArgumentCapture capture = new TypeArgumentCapture(0);
        try {
            new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) {
                @Override
                public SignatureVisitor visitReturnType() {
                    return capture;
                }
            });
        } catch (RuntimeException failure) {
            throw new SignatureUnavailableException("Generic return signature cannot be parsed", failure);
        }
        if (capture.owner == null || capture.arguments == 0 || capture.element == null) {
            throw new SignatureUnavailableException("Generic return signature does not identify a container element");
        }
        if (!capture.owner.equals(erasedReturn.getInternalName())) {
            throw new IllegalArgumentException("Generic return owner " + capture.owner
                    + " does not match erased return type " + erasedReturn);
        }
        if (capture.invalid || !capture.exact || capture.arguments != 1) {
            throw new IllegalArgumentException("Return container must have exactly one exact type argument");
        }
        String elementSignature = capture.elementSignature();
        if (!isExactObjectTypeSignature(elementSignature)) {
            throw new IllegalArgumentException("Return container element must be an exact object type");
        }
        Type element = Type.getType(elementSignature);
        if (element.getSort() != Type.OBJECT) {
            throw new IllegalArgumentException("Container element must be an exact object type");
        }
        return new Container(capture.owner, element);
    }

    public static String replaceReturnedElement(String signature, String owner, Type expected, Type replacement) {
        if (matchesArgument(signature, -1, owner, 0, replacement)) return signature;
        if (typeVariableArgument(signature, -1, owner, 0)) return signature;
        return replaceReturnedElement(signature, owner, 0, expected, replacement);
    }

    private static String replaceReturnedElement(String signature, String owner, int argument, Type expected, Type replacement) {
        return replaceReturnedElement(signature, owner, argument, List.of(), expected, replacement);
    }

    private static String replaceReturnedElement(String signature, String owner, int argument, List<Integer> path,
            Type expected, Type replacement) {
        verifyArgument(signature, -1, owner, argument, path, expected);
        SignatureWriter writer = new SignatureWriter();
        SignatureVisitor method = new SignatureVisitor(Opcodes.ASM9) {
            @Override public void visitFormalTypeParameter(String name) { writer.visitFormalTypeParameter(name); }
            @Override public SignatureVisitor visitClassBound() { return writer.visitClassBound(); }
            @Override public SignatureVisitor visitInterfaceBound() { return writer.visitInterfaceBound(); }
            @Override public SignatureVisitor visitSuperclass() { return writer.visitSuperclass(); }
            @Override public SignatureVisitor visitInterface() { return writer.visitInterface(); }
            @Override public SignatureVisitor visitParameterType() { return writer.visitParameterType(); }
            @Override public SignatureVisitor visitExceptionType() { return writer.visitExceptionType(); }
            @Override public SignatureVisitor visitReturnType() {
                return replacingType(writer.visitReturnType(), owner, argument, replacement, true, path);
            }
        };
        new SignatureReader(signature).accept(method);
        return writer.toString();
    }

    public static String replaceParameterElement(String signature, int parameter, String owner, Type expected, Type replacement) {
        if (matchesArgument(signature, parameter, owner, 0, replacement)) return signature;
        if (typeVariableArgument(signature, parameter, owner, 0)) return signature;
        return replaceParameterElement(signature, parameter, owner, 0, expected, replacement);
    }

    private static String replaceParameterElement(String signature, int parameter, String owner, int argument,
            Type expected, Type replacement) {
        return replaceParameterElement(signature, parameter, owner, argument, List.of(), expected, replacement);
    }

    public static String replaceParameterElement(String signature, int parameter, String owner, int argument,
            List<Integer> path, Type expected, Type replacement) {
        verifyArgument(signature, parameter, owner, argument, path, expected);
        SignatureWriter writer = new SignatureWriter();
        SignatureVisitor method = new SignatureVisitor(Opcodes.ASM9) {
            private int current;
            @Override public void visitFormalTypeParameter(String name) { writer.visitFormalTypeParameter(name); }
            @Override public SignatureVisitor visitClassBound() { return writer.visitClassBound(); }
            @Override public SignatureVisitor visitInterfaceBound() { return writer.visitInterfaceBound(); }
            @Override public SignatureVisitor visitSuperclass() { return writer.visitSuperclass(); }
            @Override public SignatureVisitor visitInterface() { return writer.visitInterface(); }
            @Override public SignatureVisitor visitParameterType() {
                SignatureVisitor target = writer.visitParameterType();
                if (current++ != parameter) return target;
                return replacingType(target, owner, argument, replacement, true, path);
            }
            @Override public SignatureVisitor visitReturnType() { return writer.visitReturnType(); }
            @Override public SignatureVisitor visitExceptionType() { return writer.visitExceptionType(); }
        };
        new SignatureReader(signature).accept(method);
        if (parameter >= methodParameterCount(signature)) {
            throw new IllegalArgumentException("Generic signature does not contain parameter " + parameter);
        }
        return writer.toString();
    }

    private static int methodParameterCount(String signature) {
        int[] count = {0};
        new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) {
            @Override public SignatureVisitor visitParameterType() {
                count[0]++;
                return new SignatureVisitor(Opcodes.ASM9) { };
            }
        });
        return count[0];
    }

    public static String replaceTypeArgument(String signature, String owner, int argument, Type expected, Type replacement) {
        return replaceTypeArgument(signature, owner, argument, List.of(), expected, replacement);
    }

    public static String replaceTypeArgument(String signature, String owner, int argument, List<Integer> path,
            Type expected, Type replacement) {
        if (matchesArgumentTypeAtPath(signature, owner, argument, path, replacement)) return signature;
        if (!matchesArgumentTypeAtPath(signature, owner, argument, path, expected)) {
            throw new IllegalArgumentException("Expected exact " + expected + " argument " + argument + " of " + owner
                    + " at nested path " + path);
        }
        SignatureWriter writer = new SignatureWriter();
        int[] matches = new int[1];
        new SignatureReader(signature).acceptType(replacingType(writer, owner, argument, replacement, true,
                path, List.of(), matches));
        if (matches[0] != 1) throw new IllegalArgumentException("Expected one matching container type argument");
        return writer.toString();
    }

    public static Type exactTypeArgument(String signature, String owner, int argument, List<Integer> path) {
        TypeArgumentCapture capture = captureAtPath(signature, path, argument);
        if (capture == null || capture.invalid || !capture.exact || !owner.equals(capture.owner)
                || capture.elementSignature() == null) {
            throw new IllegalArgumentException("Generic signature does not contain an exact " + owner
                    + " argument " + argument + " at nested path " + path);
        }
        try {
            return Type.getType(capture.elementSignature());
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Generic argument is not an exact JVM type", failure);
        }
    }

    private static void verifyArgument(String signature, int parameter, String owner, int argument, Type expected) {
        verifyArgument(signature, parameter, owner, argument, List.of(), expected);
    }

    private static void verifyArgument(String signature, int parameter, String owner, int argument,
            List<Integer> path, Type expected) {
        if (matchesArgumentAtPath(signature, parameter, owner, argument, path, expected)) return;
        throw new IllegalArgumentException("Expected exact " + expected + " argument " + argument + " of " + owner
                + " at nested path " + path);
    }

    private static boolean matchesArgumentAtPath(String signature, int parameter, String owner, int argument,
            List<Integer> path, Type expected) {
        String typeSignature = methodTypeSignature(signature, parameter);
        TypeArgumentCapture capture = typeSignature == null ? null : captureAtPath(typeSignature, path, argument);
        return capture != null && capture.matches(owner, argument, expected);
    }

    private static TypeArgumentCapture captureAtPath(String signature, List<Integer> path, int argument) {
        String current = signature;
        for (int index : path) {
            List<String> arguments = captureType(current, -1).argumentSignatures();
            if (index < 0 || index >= arguments.size()) return null;
            current = arguments.get(index);
            if (current == null || current.equals("*") || current.startsWith("+") || current.startsWith("-")) return null;
        }
        return captureType(current, argument);
    }

    public static String methodTypeSignature(String signature, int parameter) {
        final String[] selected = {null};
        final SignatureWriter[] writer = {null};
        SignatureVisitor method = new SignatureVisitor(Opcodes.ASM9) {
            private int current;

            @Override
            public SignatureVisitor visitParameterType() {
                int index = current++;
                if (index != parameter) return sink();
                writer[0] = new SignatureWriter();
                return writer[0];
            }

            @Override
            public SignatureVisitor visitReturnType() {
                if (parameter >= 0) return sink();
                writer[0] = new SignatureWriter();
                return writer[0];
            }
        };
        new SignatureReader(signature).accept(method);
        if (writer[0] != null) selected[0] = writer[0].toString();
        return selected[0];
    }

    private static boolean matchesArgumentTypeAtPath(String signature, String owner, int argument,
            List<Integer> path, Type expected) {
        TypeArgumentCapture capture = captureAtPath(signature, path, argument);
        return capture != null && capture.matches(owner, argument, expected);
    }

    private static boolean matchesArgument(String signature, int parameter, String owner, int argument, Type expected) {
        TypeArgumentCapture capture = new TypeArgumentCapture(argument);
        SignatureVisitor method = new SignatureVisitor(Opcodes.ASM9) {
            private int current;

            @Override
            public SignatureVisitor visitParameterType() {
                return current++ == parameter ? capture : sink();
            }

            @Override
            public SignatureVisitor visitReturnType() {
                return parameter < 0 ? capture : sink();
            }
        };
        new SignatureReader(signature).accept(method);
        return capture.matches(owner, argument, expected);
    }

    private static boolean matchesArgumentType(String signature, String owner, int argument, Type expected) {
        TypeArgumentCapture capture = captureType(signature, argument);
        return capture.matches(owner, argument, expected);
    }

    /** 判断指定泛型位置是否直接引用类型变量。 */
    public static boolean isTypeVariableArgument(String signature, String owner, int argument, List<Integer> path) {
        TypeArgumentCapture capture = captureAtPath(signature, path, argument);
        return capture != null && capture.typeVariableArgument(owner, argument);
    }

    private static boolean typeVariableArgument(String signature, int parameter, String owner, int argument) {
        TypeArgumentCapture capture = new TypeArgumentCapture(argument);
        SignatureVisitor method = new SignatureVisitor(Opcodes.ASM9) {
            private int current;

            @Override public SignatureVisitor visitParameterType() {
                return current++ == parameter ? capture : sink();
            }

            @Override public SignatureVisitor visitReturnType() {
                return parameter < 0 ? capture : sink();
            }
        };
        new SignatureReader(signature).accept(method);
        return capture.typeVariableArgument(owner, argument);
    }

    private static boolean typeVariableArgumentType(String signature, String owner, int argument) {
        return captureType(signature, argument).typeVariableArgument(owner, argument);
    }

    private static SignatureVisitor replacingType(SignatureVisitor target, String owner, int targetArgument,
            Type replacement, boolean root) {
        return replacingType(target, owner, targetArgument, replacement, root, List.of());
    }

    private static SignatureVisitor replacingType(SignatureVisitor target, String owner, int targetArgument,
            Type replacement, boolean root, List<Integer> targetPath) {
        return replacingType(target, owner, targetArgument, replacement, root, targetPath, List.of(), new int[1]);
    }

    private static SignatureVisitor replacingType(SignatureVisitor target, String owner, int targetArgument,
            Type replacement, boolean root, int[] matches) {
        return replacingType(target, owner, targetArgument, replacement, root, List.of(), List.of(), matches);
    }

    private static SignatureVisitor replacingType(SignatureVisitor target, String owner, int targetArgument,
            Type replacement, boolean root, List<Integer> targetPath, List<Integer> currentPath, int[] matches) {
        return new SignatureVisitor(Opcodes.ASM9) {
            private String rootOwner;
            private int argument;

            @Override public void visitBaseType(char descriptor) { target.visitBaseType(descriptor); }
            @Override public void visitTypeVariable(String name) { target.visitTypeVariable(name); }
            @Override public SignatureVisitor visitArrayType() { return target.visitArrayType(); }
            @Override public void visitClassType(String name) {
                if (rootOwner == null) rootOwner = name;
                target.visitClassType(name);
            }
            @Override public void visitInnerClassType(String name) { target.visitInnerClassType(name); }
            @Override public void visitEnd() { target.visitEnd(); }
            @Override public SignatureVisitor visitTypeArgument(char wildcard) {
                int index = argument++;
                if (currentPath.equals(targetPath) && owner.equals(rootOwner) && index == targetArgument) {
                    if (wildcard != SignatureVisitor.INSTANCEOF) throw new IllegalArgumentException("Container element must use an exact type argument");
                    matches[0]++;
                    SignatureVisitor value = target.visitTypeArgument(SignatureVisitor.INSTANCEOF);
                    value.visitClassType(replacement.getInternalName());
                    value.visitEnd();
                    return new SignatureVisitor(Opcodes.ASM9) { };
                }
                return replacingType(target.visitTypeArgument(wildcard), owner, targetArgument, replacement, false,
                        targetPath, appendTypePath(currentPath, index), matches);
            }
            @Override public void visitTypeArgument() { target.visitTypeArgument(); }
        };
    }

    private static List<Integer> append(List<Integer> path, int index) {
        List<Integer> result = new java.util.ArrayList<>(path);
        result.add(index);
        return List.copyOf(result);
    }

    private static SignatureVisitor sink() {
        return new SignatureVisitor(Opcodes.ASM9) { };
    }

    public static String remapMixinOwner(String signature, String mixinOwner, String targetOwner) {
        if (signature == null || mixinOwner.equals(targetOwner)) return signature;
        SignatureWriter writer = new SignatureWriter();
        Remapper remapper = new Remapper() {
            @Override
            public String map(String internalName) {
                if (internalName.equals(mixinOwner) || internalName.startsWith(mixinOwner + "$")) {
                    return targetOwner + internalName.substring(mixinOwner.length());
                }
                return internalName;
            }

            @Override
            public String mapInnerClassName(String name, String ownerName, String innerName) {
                if (name.equals(mixinOwner) || name.startsWith(mixinOwner + "$")) {
                    return targetOwner + name.substring(mixinOwner.length());
                }
                return super.mapInnerClassName(name, ownerName, innerName);
            }
        };
        try {
            new SignatureReader(signature).accept(new SignatureRemapper(writer, remapper));
        } catch (RuntimeException failure) {
            throw new SignatureUnavailableException("Mixin implementation signature cannot be parsed", failure);
        }
        return writer.toString();
    }

    /** 保留类型变量和引用泛型，仅同步方法描述符中变化的数值位置。 */
    public static String remapPrimitiveDescriptor(String signature, String original, String replacement) {
        if (signature == null) return null;
        Type[] before = Type.getArgumentTypes(original);
        Type[] after = Type.getArgumentTypes(replacement);
        SignatureWriter writer = new SignatureWriter() {
            private int parameter;

            @Override
            public SignatureVisitor visitParameterType() {
                SignatureVisitor target = super.visitParameterType();
                int position = parameter++;
                return primitiveSignature(target, before[position], after[position]);
            }

            @Override
            public SignatureVisitor visitReturnType() {
                return primitiveSignature(super.visitReturnType(), Type.getReturnType(original), Type.getReturnType(replacement));
            }
        };
        new SignatureReader(signature).accept(writer);
        return writer.toString();
    }

    private static SignatureVisitor primitiveSignature(SignatureVisitor visitor, Type original, Type replacement) {
        if (original.equals(replacement)) return visitor;
        return new SignatureVisitor(Opcodes.ASM9) {
            @Override
            public void visitBaseType(char descriptor) {
                if (replacement.getSort() == Type.OBJECT) {
                    visitor.visitClassType(replacement.getInternalName());
                    visitor.visitEnd();
                } else {
                    visitor.visitBaseType(replacement.getDescriptor().charAt(0));
                }
            }
        };
    }

    public static List<ElementChange> methodChanges(String original, String updated) {
        if (original == null || updated == null || original.equals(updated)) return List.of();
        List<MethodElement> before = methodElements(original);
        List<MethodElement> after = methodElements(updated);
        if (before.size() != after.size()) throw new IllegalArgumentException("Method signature structure changed");
        List<ElementChange> changes = new java.util.ArrayList<>();
        for (int position = 0; position < before.size(); position++) {
            MethodElement oldElement = before.get(position);
            MethodElement newElement = after.get(position);
            if (oldElement.parameter() != newElement.parameter()) {
                throw new IllegalArgumentException("Method signature position changed at " + position);
            }
            TypeArgumentCapture oldType = oldElement.capture();
            TypeArgumentCapture newType = newElement.capture();
            verifySameCaptureShape(oldType, newType, "method signature position " + position);
            changes.addAll(elementChanges(oldType, newType, oldElement.parameter()));
        }
        return List.copyOf(changes);
    }

    public static List<ElementChange> typeChanges(String original, String updated) {
        if (original == null || updated == null || original.equals(updated)) return List.of();
        TypeArgumentCapture before = captureType(original);
        TypeArgumentCapture after = captureType(updated);
        verifySameCaptureShape(before, after, "local variable signature");
        return elementChanges(before, after, -2);
    }

    private static List<ElementChange> elementChanges(TypeArgumentCapture before, TypeArgumentCapture after,
            int parameter) {
        Map<GenericArgumentPosition, String> original = genericArguments(before);
        Map<GenericArgumentPosition, String> updated = genericArguments(after);
        if (!original.keySet().equals(updated.keySet())) {
            throw new IllegalArgumentException("Generic signature argument positions changed");
        }
        List<ElementChange> changes = new java.util.ArrayList<>();
        for (var entry : original.entrySet()) {
            String oldValue = entry.getValue();
            String newValue = updated.get(entry.getKey());
            if (oldValue.equals(newValue)) continue;
            if (isExactObjectTypeSignature(oldValue) && isExactObjectTypeSignature(newValue)) {
                GenericArgumentPosition position = entry.getKey();
                changes.add(new ElementChange(parameter, position.owner(), position.argument(), position.path(),
                        Type.getType(oldValue), Type.getType(newValue)));
                continue;
            }
            if (!hasChangedDescendant(entry.getKey(), original, updated)) {
                throw new IllegalArgumentException("Unsupported generic signature change at " + entry.getKey());
            }
        }
        return List.copyOf(changes);
    }

    private static boolean hasChangedDescendant(GenericArgumentPosition parent,
            Map<GenericArgumentPosition, String> original, Map<GenericArgumentPosition, String> updated) {
        List<Integer> descendantPath = new java.util.ArrayList<>(parent.path());
        descendantPath.add(parent.argument());
        return original.entrySet().stream().anyMatch(entry -> entry.getKey().path().size() >= descendantPath.size()
                && entry.getKey().path().subList(0, descendantPath.size()).equals(descendantPath)
                && !entry.getValue().equals(updated.get(entry.getKey())));
    }

    private static Map<GenericArgumentPosition, String> genericArguments(TypeArgumentCapture capture) {
        Map<GenericArgumentPosition, String> arguments = new java.util.LinkedHashMap<>();
        collectGenericArguments(capture, List.of(), arguments);
        return arguments;
    }

    private static void collectGenericArguments(TypeArgumentCapture capture, List<Integer> path,
            Map<GenericArgumentPosition, String> arguments) {
        for (int index = 0; index < capture.argumentSignatures().size(); index++) {
            String signature = capture.argumentSignatures().get(index);
            if (signature == null || signature.equals("*") || signature.startsWith("+") || signature.startsWith("-")) {
                continue;
            }
            GenericArgumentPosition position = new GenericArgumentPosition(path, capture.owner, index);
            arguments.put(position, signature);
            if (signature.startsWith("L") && signature.contains("<")) {
                        collectGenericArguments(captureType(signature), appendGenericPath(path, index), arguments);
            }
        }
    }

    private static List<Integer> appendGenericPath(List<Integer> path, int argument) {
        List<Integer> result = new java.util.ArrayList<>(path);
        result.add(argument);
        return List.copyOf(result);
    }

    private record GenericArgumentPosition(List<Integer> path, String owner, int argument) {
        private GenericArgumentPosition { path = List.copyOf(path); }
    }

    private static void verifySameCaptureShape(TypeArgumentCapture before, TypeArgumentCapture after, String location) {
        if (!java.util.Objects.equals(before.owner, after.owner) || before.arguments != after.arguments
                || before.argumentSignatures().size() != after.argumentSignatures().size()) {
            throw new IllegalArgumentException("Generic signature shape changed at " + location);
        }
    }

    private static List<MethodElement> methodElements(String signature) {
        List<MethodElement> elements = new java.util.ArrayList<>();
        new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) {
            private int parameter;

            @Override
            public SignatureVisitor visitParameterType() {
                TypeArgumentCapture capture = new TypeArgumentCapture(-1);
                elements.add(new MethodElement(parameter++, capture));
                return capture;
            }

            @Override
            public SignatureVisitor visitReturnType() {
                TypeArgumentCapture capture = new TypeArgumentCapture(-1);
                elements.add(new MethodElement(-1, capture));
                return capture;
            }
        });
        return List.copyOf(elements);
    }

    private record MethodElement(int parameter, TypeArgumentCapture capture) { }

    public static String applyMethodRewrites(String signature, MethodKey method, List<SignatureRewrite> rewrites) {
        if (signature == null && !rewrites.isEmpty()) {
            throw new SignatureUnavailableException("Method generic signature is missing for planned rewrites");
        }
        String result = signature;
        for (SignatureRewrite rewrite : rewrites.stream().sorted(java.util.Comparator
                .comparing(value -> value.position().toString())).toList()) {
            SignaturePosition position = rewrite.position();
            if (!position.method().equals(method) || position.kind() == SignaturePosition.Kind.LOCAL_VARIABLE) {
                throw new IllegalArgumentException("Signature rewrite does not belong to method signature " + position);
            }
            if (position.kind() == SignaturePosition.Kind.METHOD_RETURN) {
                result = replaceReturnedElement(result, position.containerOwner(), position.argument(),
                        position.typePath(), rewrite.originalType(), rewrite.targetType());
            } else {
                result = replaceParameterElement(result, position.index(), position.containerOwner(),
                        position.argument(), position.typePath(), rewrite.originalType(), rewrite.targetType());
            }
        }
        return result;
    }

    public static String applyTypeRewrites(String signature, MethodKey method, int entryIndex,
            List<SignatureRewrite> rewrites) {
        if (signature == null && !rewrites.isEmpty()) {
            throw new SignatureUnavailableException("Local variable generic signature is missing for planned rewrites");
        }
        String result = signature;
        for (SignatureRewrite rewrite : rewrites.stream().sorted(java.util.Comparator
                .comparing(value -> value.position().toString())).toList()) {
            SignaturePosition position = rewrite.position();
            if (!position.method().equals(method) || position.kind() != SignaturePosition.Kind.LOCAL_VARIABLE
                    || position.index() != entryIndex) {
                throw new IllegalArgumentException("Signature rewrite does not belong to local variable " + position);
            }
            result = replaceTypeArgument(result, position.containerOwner(), position.argument(), position.typePath(),
                    rewrite.originalType(), rewrite.targetType());
        }
        return result;
    }

    private static TypeArgumentCapture captureType(String signature) {
        return captureType(signature, -1);
    }

    private static TypeArgumentCapture captureType(String signature, int argument) {
        TypeArgumentCapture capture = new TypeArgumentCapture(argument);
        new SignatureReader(signature).acceptType(capture);
        return capture;
    }

    private static List<Integer> appendTypePath(List<Integer> path, int index) {
        List<Integer> result = new java.util.ArrayList<>(path);
        result.add(index);
        return List.copyOf(result);
    }

    private static boolean isExactObjectTypeSignature(String signature) {
        return signature != null && signature.startsWith("L") && signature.endsWith(";")
                && signature.indexOf('<') < 0 && signature.indexOf('>') < 0 && signature.indexOf('.') < 0;
    }

    private static final class TypeArgumentCapture extends SignatureVisitor {
        private final int targetArgument;
        private String owner;
        private int arguments;
        private boolean invalid;
        private boolean exact;
        private SignatureWriter element;
        private final List<SignatureWriter> argumentSignatures = new java.util.ArrayList<>();
        private final List<String> argumentPrefixes = new java.util.ArrayList<>();

        private TypeArgumentCapture(int targetArgument) {
            super(Opcodes.ASM9);
            this.targetArgument = targetArgument;
        }

        @Override
        public void visitClassType(String name) {
            if (owner == null) owner = name;
        }

        @Override
        public void visitInnerClassType(String name) {
            invalid = true;
        }

        @Override
        public void visitTypeVariable(String name) {
            invalid = true;
        }

        @Override
        public SignatureVisitor visitArrayType() {
            invalid = true;
            return sink();
        }

        @Override
        public void visitBaseType(char descriptor) {
            invalid = true;
        }

        @Override
        public SignatureVisitor visitTypeArgument(char wildcard) {
            int index = arguments++;
            SignatureWriter capture = new SignatureWriter();
            argumentSignatures.add(capture);
            argumentPrefixes.add(wildcard == SignatureVisitor.INSTANCEOF ? "" : Character.toString(wildcard));
            if (index == targetArgument) {
                element = capture;
                exact = wildcard == SignatureVisitor.INSTANCEOF;
            }
            return capture;
        }

        @Override
        public void visitTypeArgument() {
            arguments++;
            if (arguments - 1 == targetArgument) invalid = true;
            argumentSignatures.add(null);
            argumentPrefixes.add("*");
        }

        boolean matches(String expectedOwner, int argument, Type expected) {
            return !invalid && expectedOwner.equals(owner) && argument == targetArgument && exact
                    && element != null && element.toString().equals(expected.getDescriptor());
        }

        boolean typeVariableArgument(String expectedOwner, int argument) {
            return expectedOwner.equals(owner) && argument == targetArgument && elementSignature().startsWith("T");
        }

        String elementSignature() {
            return element == null ? null : element.toString();
        }

        List<String> argumentSignatures() {
            List<String> result = new java.util.ArrayList<>();
            for (int index = 0; index < argumentSignatures.size(); index++) {
                SignatureWriter writer = argumentSignatures.get(index);
                result.add(writer == null ? argumentPrefixes.get(index) : argumentPrefixes.get(index) + writer);
            }
            return result;
        }
    }

}
