package com.skillsjars.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

@Mojo(name = "extract", requiresDependencyResolution = ResolutionScope.TEST)
public class ExtractMojo extends AbstractMojo {

    @Parameter(property = "dir")
    private String dir;

    @Parameter(property = "useSkillsNameAsDirectory", defaultValue = "false")
    private Boolean useSkillsNameAsDirectory;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${mojoExecution}", readonly = true)
    private MojoExecution mojoExecution;

    // Package-private setters for testing
    void setDir(String dir) {
        this.dir = dir;
    }

    void setUseSkillsNameAsDirectory(Boolean useSkillsNameAsDirectory) {
        this.useSkillsNameAsDirectory = useSkillsNameAsDirectory;
    }

    void setProject(MavenProject project) {
        this.project = project;
    }

    void setMojoExecution(MojoExecution mojoExecution) {
        this.mojoExecution = mojoExecution;
    }

    private static final String[] SKILLS_PREFIXES = {
        "META-INF/skills/",
        "META-INF/resources/skills/"
    };

    @Override
    public void execute() throws MojoExecutionException {
        if (!project.isExecutionRoot()) {
            getLog().info(String.format("Skipping %s: not the execution root", project.getArtifactId()));
            return;
        }

        if (dir == null || dir.trim().isEmpty()) {
            throw new MojoExecutionException("The 'dir' parameter is required. Use -Ddir=<path>");
        }

        getLog().info(String.format("Extracting SkillsJars to: %s", dir));

        Path outputPath = Paths.get(dir);

        try {
            Files.createDirectories(outputPath);
        } catch (IOException e) {
            throw new MojoExecutionException(String.format("Failed to prepare output directory: %s", outputPath), e);
        }

        Set<Artifact> candidates = findSkillsJars();
        Map<String, String> extractedPaths = new HashMap<>();
        int extractedCount = 0;

        for (Artifact artifact : candidates) {
            try {
                if (extractSkillsJar(artifact, outputPath, extractedPaths)) {
                    extractedCount++;
                }
            } catch (IOException e) {
                throw new MojoExecutionException(String.format("Failed to extract: %s", artifact), e);
            }
        }

        getLog().info(String.format("Found %d SkillsJar(s)", extractedCount));
        getLog().info("Successfully extracted SkillsJars");
    }

    private Set<Artifact> findSkillsJars() {
        Set<Artifact> result = new HashSet<>();

        // Collect from project dependencies
        // todo: do we need to support project artifacts?
        Set<Artifact> projectArtifacts = project.getArtifacts();
        for (Artifact artifact : projectArtifacts) {
            if (isSkillsJarCandidate(artifact)) {
                result.add(artifact);
            }
        }

        // Collect from plugin dependencies (<plugin><dependencies>...</dependencies></plugin>)
        if (mojoExecution != null) {
            var mojoDescriptor = mojoExecution.getMojoDescriptor();
            if (mojoDescriptor != null) {
                var pluginDescriptor = mojoDescriptor.getPluginDescriptor();
                if (pluginDescriptor != null && pluginDescriptor.getArtifacts() != null) {
                    for (Artifact artifact : pluginDescriptor.getArtifacts()) {
                        if (isSkillsJarCandidate(artifact)) {
                            result.add(artifact);
                        }
                    }
                }
            }
        }

        return result;
    }

    private boolean isSkillsJarCandidate(Artifact artifact) {
        // Skip maven-plugin artifacts
        if ("maven-plugin".equals(artifact.getType())) {
            return false;
        }
        // Accept jar artifacts from any groupId
        return "jar".equals(artifact.getType());
    }

    private static String matchSkillsPrefix(String entryName) {
        for (String prefix : SKILLS_PREFIXES) {
            if (entryName.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    private boolean extractSkillsJar(Artifact artifact, Path outputPath, Map<String, String> extractedPaths)
            throws IOException, MojoExecutionException {
        File jarFile = artifact.getFile();
        if (jarFile == null || !jarFile.exists()) {
            getLog().warn(String.format("Artifact file not found: %s", artifact));
            return false;
        }

        // First pass: find all SKILL.md files to identify skill roots
        Map<String, String> skillRoots = identifySkillRoots(artifact, jarFile, useSkillsNameAsDirectory);

        // Skip if no skills found
        if (skillRoots.isEmpty()) {
            return false;
        }

        getLog().info("Extracting: " + artifact);

        // Second pass: extract files using the skill roots
        extractFiles(artifact, outputPath, extractedPaths, jarFile, skillRoots);
        return true;
    }

    // Refuses a path that could resolve outside its base directory: an empty, "." or ".." segment,
    // a leading '/', or a segment with '\\', ':' (Windows separators and drive letters) or a control character.
    private static void checkSafePath(Artifact artifact, String entryName, String path) throws MojoExecutionException {
        boolean safe = !path.startsWith("/");
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0
                    || segment.chars().anyMatch(Character::isISOControl)) {
                safe = false;
            }
        }
        if (!safe) {
            throw new MojoExecutionException(String.format("Unsafe path in %s: %s", artifact, entryName));
        }
    }

    private static Map<String, String> identifySkillRoots(Artifact artifact, File jarFile, Boolean useSkillsNameAsDirectory)
            throws IOException, MojoExecutionException {
        Map<String, String> skillRoots = new HashMap<>();
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                String prefix = matchSkillsPrefix(entryName);

                // Validate every path under the skills prefix (skill roots and the files under them) before anything is deleted or written
                if (prefix != null) {
                    String relativePath = entryName.substring(prefix.length());
                    if (entry.isDirectory() && relativePath.endsWith("/")) {
                        relativePath = relativePath.substring(0, relativePath.length() - 1);
                    }
                    if (!relativePath.isEmpty()) {
                        checkSafePath(artifact, entryName, relativePath);
                    }
                }

                if (prefix != null && entryName.endsWith("/SKILL.md")) {
                    String relativePath = entryName.substring(prefix.length());
                    String skillRoot = relativePath.substring(0, relativePath.length() - "/SKILL.md".length());
                    String skillsDirName;
                    if (Boolean.TRUE.equals(useSkillsNameAsDirectory)) {
                        skillsDirName = skillRoot.substring(skillRoot.lastIndexOf("/") + 1);
                    } else {
                        skillsDirName = String.format("skillsjars__%s", skillRoot.replace("/", "__"));
                    }
                    checkSafePath(artifact, entryName, skillsDirName);
                    skillRoots.put(skillRoot + "/", skillsDirName);
                }
            }
        }
        return skillRoots;
    }

    private void extractFiles(Artifact artifact, Path outputPath, Map<String, String> extractedPaths, File jarFile, Map<String, String> skillRoots) throws IOException, MojoExecutionException {
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            Set<String> deletedSkillDirs = new HashSet<>();

            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                String prefix = matchSkillsPrefix(entryName);

                if (prefix == null) {
                    continue;
                }

                if (entry.isDirectory()) {
                    continue;
                }

                String relativePath = entryName.substring(prefix.length());

                // Find the skill root for this file
                String skillRoot = null;
                String skillDirName = null;
                for (Map.Entry<String, String> root : skillRoots.entrySet()) {
                    if (relativePath.startsWith(root.getKey())) {
                        skillRoot = root.getKey();
                        skillDirName = root.getValue();
                        break;
                    }
                }

                if (skillRoot == null) {
                    getLog().warn("Skipping file not under a SKILL.md root: " + relativePath);
                    continue;
                }

                // Build target path: skillsjars__{skillDirName}/{remainder}
                String remainder = relativePath.substring(skillRoot.length());
                Path skillDir = outputPath.resolve(skillDirName);
                Path targetPath = skillDir.resolve(remainder);

                // Second guard: the skill directory is a direct child of the output directory and the file is inside it
                Path normalizedOutput = outputPath.toAbsolutePath().normalize();
                Path normalizedSkillDir = skillDir.toAbsolutePath().normalize();
                if (!normalizedOutput.equals(normalizedSkillDir.getParent())
                        || !targetPath.toAbsolutePath().normalize().startsWith(normalizedSkillDir)) {
                    throw new MojoExecutionException(String.format("Unsafe path in %s: %s", artifact, entryName));
                }

                // Delete the skill directory before first extraction
                if (!deletedSkillDirs.contains(skillDirName)) {
                    deleteDirectory(skillDir);
                    deletedSkillDirs.add(skillDirName);
                }

                String conflictKey = skillDirName + "/" + remainder;
                if (extractedPaths.containsKey(conflictKey)) {
                    throw new MojoExecutionException(
                            String.format("Path conflict detected: %s exists in both %s and %s", conflictKey, extractedPaths.get(conflictKey), artifact)
                    );
                }

                extractedPaths.put(conflictKey, artifact.toString());

                Files.createDirectories(targetPath.getParent());

                try (InputStream is = jar.getInputStream(entry)) {
                    Files.copy(is, targetPath);
                }

                getLog().debug(String.format("Extracted: %s", conflictKey));
            }
        }
    }

    private void deleteDirectory(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }

        try (Stream<Path> pathStream = Files.walk(path)) {
            pathStream.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            getLog().warn(String.format("Failed to delete: %s", p));
                        }
                    });
        }
    }
}
