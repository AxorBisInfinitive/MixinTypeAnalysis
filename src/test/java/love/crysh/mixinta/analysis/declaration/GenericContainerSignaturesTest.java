package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import org.objectweb.asm.Type;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenericContainerSignaturesTest {
    @Test
    void appliesMultipleStructuredRewritesToTheFrozenOriginalSignature() {
        MethodKey method = new MethodKey("sample/Subject", "pass",
                "(Ljava/util/Queue;Ljava/util/Queue;)V");
        String original = "(Ljava/util/Queue<Ljava/lang/Long;>;Ljava/util/Queue<Ljava/lang/Long;>;)V";
        List<SignatureRewrite> rewrites = List.of(
                new SignatureRewrite(SignaturePosition.methodParameter(method, 0, "java/util/Queue", 0),
                        Type.getObjectType("java/lang/Long"), Type.getObjectType("sample/BlockPos"), List.of()),
                new SignatureRewrite(SignaturePosition.methodParameter(method, 1, "java/util/Queue", 0),
                        Type.getObjectType("java/lang/Long"), Type.getObjectType("sample/BlockPos"), List.of()));

        String firstRewrite = GenericContainerSignatures.applyMethodRewrites(original, method, List.of(rewrites.getFirst()));
        assertEquals("(Ljava/util/Queue<Lsample/BlockPos;>;Ljava/util/Queue<Ljava/lang/Long;>;)V", firstRewrite);
        String rewritten = GenericContainerSignatures.applyMethodRewrites(firstRewrite, method, List.of(rewrites.get(1)));

        assertEquals("(Ljava/util/Queue<Lsample/BlockPos;>;Ljava/util/Queue<Lsample/BlockPos;>;)V", rewritten);
    }

    @Test
    void onlyRewritesAnExactLongContainerArgument() {
        String signature = "(Ljava/util/Queue<Ljava/lang/String;>;)V";

        assertThrows(IllegalArgumentException.class, () -> GenericContainerSignatures.replaceParameterElement(signature,
                0, "java/util/Queue", Type.getObjectType("java/lang/Long"), Type.getObjectType("sample/BlockPos")));
    }

    @Test
    void reportsPrimitiveReturnWrapperChangesAsStructuredGenericEdits() {
        String original = "Ljava/util/List<Ljava/lang/Integer;>;";
        String rewritten = "Ljava/util/List<Ljava/lang/Long;>;";

        assertEquals(List.of(new GenericContainerSignatures.ElementChange(-2, "java/util/List", 0, List.of(),
                        Type.getObjectType("java/lang/Integer"), Type.getObjectType("java/lang/Long"))),
                GenericContainerSignatures.typeChanges(original, rewritten));
    }

    @Test
    void distinguishesUnavailableReturnSignaturesFromUnsupportedShapes() {
        var missing = assertThrows(GenericContainerSignatures.SignatureUnavailableException.class,
                () -> GenericContainerSignatures.returnedElement(null, Type.getObjectType("java/util/Queue")));
        var raw = assertThrows(GenericContainerSignatures.SignatureUnavailableException.class,
                () -> GenericContainerSignatures.returnedElement("()Ljava/util/Queue;", Type.getObjectType("java/util/Queue")));
        var malformed = assertThrows(GenericContainerSignatures.SignatureUnavailableException.class,
                () -> GenericContainerSignatures.returnedElement("()L", Type.getObjectType("java/util/Queue")));
        var unsupported = assertThrows(IllegalArgumentException.class,
                () -> GenericContainerSignatures.returnedElement("()Ljava/util/Map<Ljava/lang/Long;Ljava/lang/Long;>;",
                        Type.getObjectType("java/util/Map")));
        var wildcard = assertThrows(IllegalArgumentException.class,
                () -> GenericContainerSignatures.returnedElement("()Ljava/util/Queue<+Lsample/BlockPos;>;",
                        Type.getObjectType("java/util/Queue")));
        var nested = assertThrows(IllegalArgumentException.class,
                () -> GenericContainerSignatures.returnedElement(
                        "()Ljava/util/Queue<Ljava/util/List<Ljava/lang/Long;>;>;", Type.getObjectType("java/util/Queue")));

        assertTrue(missing.getMessage().contains("missing"));
        assertTrue(raw.getMessage().contains("element"));
        assertTrue(malformed.getMessage().contains("cannot be parsed"));
        assertFalse(unsupported instanceof GenericContainerSignatures.SignatureUnavailableException);
        assertFalse(wildcard instanceof GenericContainerSignatures.SignatureUnavailableException);
        assertFalse(nested instanceof GenericContainerSignatures.SignatureUnavailableException);
    }

    @Test
    void remapsMixinAndNestedMixinTypesWithoutChangingExternalTypes() {
        String signature = "(Lsample/SubjectMixin$Helper;Lsample/SubjectMixin<Ljava/lang/String;>.Nested;"
                + "Ljava/util/Queue<Lsample/SubjectMixin$Nested;>;)"
                + "Ljava/util/Map<Lsample/External;Lsample/SubjectMixin;>;";

        String remapped = GenericContainerSignatures.remapMixinOwner(signature,
                "sample/SubjectMixin", "sample/Subject");

        assertEquals("(Lsample/Subject$Helper;Lsample/Subject<Ljava/lang/String;>.Nested;"
                + "Ljava/util/Queue<Lsample/Subject$Nested;>;)"
                + "Ljava/util/Map<Lsample/External;Lsample/Subject;>;", remapped);
    }

    @Test
    void appliesARewriteToANestedGenericSignaturePosition() {
        String original = "(Ljava/util/Queue<Ljava/util/Map<Ljava/lang/Long;Ljava/lang/Long;>;>;)V";
        String expected = "(Ljava/util/Queue<Ljava/util/Map<Ljava/lang/Long;Lsample/BlockPos;>;>;)V";

        String rewritten = GenericContainerSignatures.replaceParameterElement(original, 0, "java/util/Map", 1,
                List.of(0), Type.getObjectType("java/lang/Long"), Type.getObjectType("sample/BlockPos"));

        assertEquals(expected, rewritten);
        assertEquals(List.of(new GenericContainerSignatures.ElementChange(0, "java/util/Map", 1, List.of(0),
                        Type.getObjectType("java/lang/Long"), Type.getObjectType("sample/BlockPos"))),
                GenericContainerSignatures.methodChanges(original, rewritten));
    }
}
