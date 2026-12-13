package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.selfknowledge.extraction.SelfFactExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoryOnboardingServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsMavenAndSpringBootProject() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <artifactId>demo</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Path app = tempDir.resolve("src/main/java/demo/DemoApplication.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, """
                package demo;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class DemoApplication {
                    public static void main(String[] args) {
                    }
                }
                """);

        RepositoryHealthReport report = new RepositoryOnboardingService(new SelfFactExtractor()).analyze(tempDir);

        assertTrue(report.techStacks().contains("Java"));
        assertTrue(report.techStacks().contains("Maven"));
        assertTrue(report.techStacks().contains("Spring Boot"));
        assertTrue(report.buildCommands().contains("mvn -DskipTests package"));
        assertTrue(report.testCommands().contains("mvn test"));
        assertTrue(report.runCommands().contains("mvn spring-boot:run"));
        assertTrue(report.entryPoints().stream().anyMatch(path -> path.endsWith("DemoApplication.java")));
    }

    @Test
    void detectsNodeProjectScripts() throws Exception {
        Files.writeString(tempDir.resolve("package.json"), """
                {
                  "name": "demo-ui",
                  "main": "src/main.ts",
                  "scripts": {
                    "dev": "vite",
                    "build": "vite build",
                    "test": "vitest"
                  }
                }
                """);

        RepositoryHealthReport report = new RepositoryOnboardingService(new SelfFactExtractor()).analyze(tempDir);

        assertTrue(report.techStacks().contains("Node.js"));
        assertTrue(report.buildCommands().stream().anyMatch(command -> command.contains("npm run build")));
        assertTrue(report.testCommands().stream().anyMatch(command -> command.contains("npm run test")));
        assertTrue(report.runCommands().stream().anyMatch(command -> command.contains("npm run dev")));
        assertFalse(report.entryPoints().isEmpty());
    }

    @Test
    void analyzesCurrentRepositoryWithoutThrowing() {
        RepositoryHealthReport report = new RepositoryOnboardingService(new SelfFactExtractor())
                .analyze(Path.of("").toAbsolutePath().normalize());

        assertTrue(report.techStacks().contains("Java"));
        assertTrue(report.techStacks().contains("Maven"));
        assertTrue(report.techStacks().contains("Spring Boot"));
        assertTrue(report.techStacks().contains("Node.js"));
        assertFalse(report.codeFacts().isEmpty());
    }
}
