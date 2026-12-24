package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.WorkspaceFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A1-05：引用查找的 Java 精确匹配、非 Java 近似、路径限定与截断。 */
class CodeReferenceServiceTest {

    @TempDir
    Path workspace;

    private final CodeReferenceService service = new CodeReferenceService(new WorkspaceFileService());

    @Test
    void findsJavaDeclarationAndReferencesButIgnoresCommentsAndStrings() throws IOException {
        write("src/A.java", """
                public class A {
                    private String name;
                    // name 出现在注释里不算
                    String label = "name";
                    void run() {
                        System.out.println(name);
                    }
                }
                """);

        CodeReferenceService.ReferenceResult result =
                service.findReferences(workspace.toString(), "name", "", 100);

        assertEquals(1, result.files().size(), result.files().toString());
        CodeReferenceService.FileRefs file = result.files().get(0);
        assertEquals("src/A.java", file.path());
        assertFalse(file.approximate(), "Java 文件应使用语法树精确匹配");
        assertEquals(1, result.declarations());
        assertEquals(1, result.references());
        assertTrue(file.occurrences().stream().anyMatch(o -> o.line() == 2 && o.declaration()));
        assertTrue(file.occurrences().stream().anyMatch(o -> o.line() == 6 && !o.declaration()));
        assertTrue(file.occurrences().stream().noneMatch(o -> o.line() == 3 || o.line() == 4),
                "注释与字符串里的同名内容不应计入");
    }

    @Test
    void marksNonJavaMatchesAsApproximate() throws IOException {
        write("frontend/src/api/orders.ts", """
                export function saveOrder() {
                  return 1;
                }
                const saved = saveOrder();
                """);

        CodeReferenceService.ReferenceResult result =
                service.findReferences(workspace.toString(), "saveOrder", "", 100);

        assertEquals(1, result.files().size());
        CodeReferenceService.FileRefs file = result.files().get(0);
        assertTrue(file.approximate(), "非 Java 文件只能按词边界近似");
        assertEquals(2, file.occurrences().size());
    }

    @Test
    void limitsSearchToSubDirectory() throws IOException {
        write("src/a/Foo.java", "public class Foo {\n}\n");
        write("other/b/Bar.java", "public class Bar {\n    Foo foo;\n}\n");

        CodeReferenceService.ReferenceResult result =
                service.findReferences(workspace.toString(), "Foo", "src", 100);

        assertEquals(1, result.files().size());
        assertEquals("src/a/Foo.java", result.files().get(0).path());
    }

    @Test
    void rejectsQualifiedSymbolNames() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.findReferences(workspace.toString(), "Foo.bar", "", 100));
        assertTrue(e.getMessage().contains("单个标识符"), e.getMessage());
    }

    @Test
    void truncatesWhenHittingResultLimit() throws IOException {
        StringBuilder source = new StringBuilder("public class Many {\n");
        for (int i = 0; i < 5; i++) {
            source.append("    void m").append(i).append("() {\n        target();\n    }\n");
        }
        source.append("    void target() {\n    }\n}\n");
        write("Many.java", source.toString());

        CodeReferenceService.ReferenceResult result =
                service.findReferences(workspace.toString(), "target", "", 2);

        assertEquals(2, result.total());
        assertTrue(result.truncated(), "达到返回上限时应标记截断");
    }

    @Test
    void skipsIgnoredDirectories() throws IOException {
        write("node_modules/pkg/index.js", "export function target() {}\ntarget();\n");
        write("src/A.java", "public class A {\n    void target() {\n    }\n}\n");

        CodeReferenceService.ReferenceResult result =
                service.findReferences(workspace.toString(), "target", "", 100);

        assertEquals(1, result.files().size());
        assertEquals("src/A.java", result.files().get(0).path());
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = workspace.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
