package io.edap.plugin.mvn;

import io.edap.json.Eson;
import io.edap.json.JsonArray;
import io.edap.json.JsonObject;
import io.edap.util.CollectionUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.*;
import org.apache.maven.project.MavenProject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.jar.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

@Mojo(name = "package",
        defaultPhase = LifecyclePhase.PROCESS_CLASSES,
        requiresDependencyResolution = ResolutionScope.COMPILE)
public class EdapAppPackageMojo extends AbstractMojo {

    /** 插件坐标(artifactId)。Maven 3.0+ 注入 */
    @Parameter(defaultValue = "${plugin.artifactId}", readonly = true)
    private String pluginArtifactId;

    /** 插件坐标(groupId) */
    @Parameter(defaultValue = "${plugin.groupId}", readonly = true)
    private String pluginGroupId;

    /** 插件坐标(version) */
    @Parameter(defaultValue = "${plugin.version}", readonly = true)
    private String pluginVersion;

    /** 当前 JDK specification version,如 "17" */
    @Parameter(defaultValue = "${java.specification.version}", readonly = true)
    private String javaSpecVersion;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {

        getLog().info("Build edap's ear package start...");
        String earFile = project.getBasedir().getAbsolutePath() + "/target/" + project.getName();
        LocalDateTime buildTime = LocalDateTime.now();
        if (project.getVersion().endsWith("-SNAPSHOT")) {
            earFile += "-T" + buildTime.format(TIME_FORMATTER);
        }
        earFile += "-" + project.getVersion() + ".ear";

        if (project.getVersion().endsWith("-SNAPSHOT")) {
            File targetDir = new File(project.getBasedir().getAbsolutePath() + "/target/");
            if (targetDir.exists() && targetDir.isDirectory()) {
                String[] names = targetDir.list();
                List<String> snapEars = new ArrayList<>();
                for (String name : names) {
                    if (name.startsWith(project.getName() + "-T") && name.endsWith("-SNAPSHOT.ear")) {
                        snapEars.add(name);
                    }
                }
                Collections.sort(snapEars);
                Collections.reverse(snapEars);

                if (snapEars.size() > 4) {
                    int size = snapEars.size() - 4;
                    for (int i=0;i<size;i++) {
                        String name = snapEars.get(snapEars.size() - 1);
                        getLog().info("remove file " + name);
                        File oldFile = new File(targetDir, name);
                        getLog().info("remove file " + name + ",exists:" + oldFile.exists());
                        if (oldFile.exists()) {
                            boolean deleted = oldFile.delete();
                            getLog().info("remove file " + name + ",deleted:" + deleted);
                        }
                        snapEars.remove(snapEars.size() - 1);
                    }
                }
            }
        }

        Set<Artifact> artifacts = project.getArtifacts();
        Path outJar = Paths.get(earFile);
        try {
            Files.createDirectories(outJar.getParent());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        List<String> edapContainerLibs = new ArrayList<>();
        try (BufferedReader bin = new BufferedReader(new InputStreamReader(
                EdapAppPackageMojo.class.getResourceAsStream("/edap-container-boot-lib.txt")))) {
            String line = bin.readLine();
            while (line != null) {
                if (line.trim().length() > 0) {
                    edapContainerLibs.add(line);
                }
                line = bin.readLine();
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Set<String> written = new HashSet<>();
        written.add(JarFile.MANIFEST_NAME);

        Manifest manifest = buildManifestMf();
        try (JarOutputStream jos = new JarOutputStream(
                new FileOutputStream(earFile), manifest)) {

            addBuildJson(jos, buildTime);
            addMavenFiles(jos);

            // 编译输出目录:默认是 ${project.basedir}/target/classes
            File classesDir = new File(project.getBuild().getOutputDirectory());

            String classesPrefix = "APP-INF/classes/";
            if (classesDir.isDirectory()) {
                if (classesDir.list().length != 0) {
                    addDirectoryRecursive(jos, classesDir.toPath(), classesDir.toPath(),
                            ensureTrailingSlash(classesPrefix), written);
                }
            }

            jos.putNextEntry(new JarEntry("APP-INF/"));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("APP-INF/lib/"));
            jos.closeEntry();
            for (Artifact artifact : artifacts) {
                if (!"compile".equalsIgnoreCase(artifact.getScope())) {
                    continue;
                }
                String key = artifact.getGroupId() + ":" + artifact.getArtifactId();
                if (edapContainerLibs.contains(key)) {
                    continue;
                }
                /*
                 * mvn test（只跑到 test 阶段）时，同一 reactor 内的依赖模块还没走到 package，
                 * artifact.getFile() 指向的是 target/classes 这个目录 —— Files.copy 会抛
                 * "Is a directory"，ear 直接打包失败。目录形态的 artifact 只能来自
                 * 未打包的 reactor 模块，没有 jar 可嵌，跳过即可。
                 */
                File artifactFile = artifact.getFile();
                if (artifactFile == null || artifactFile.isDirectory()) {
                    getLog().info("skip unpackaged reactor artifact " + key);
                    continue;
                }
                addNestedJar(jos, artifactFile.toPath(), "APP-INF/lib/" + artifactFile.getName());
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        getLog().info("Build edap's ear package finished!");
    }

    private File getTopLevelBaseDir(MavenProject project) {
        String groupId = project.getGroupId();
        MavenProject parent = project.getParent();
        while (parent != null && parent.getGroupId().equals(groupId)) {
            project = parent;
            parent = project.getParent();
        }
        return project.getBasedir();
    }

    private File getGitDir(MavenProject project) {
        File baseDir = project.getBasedir();
        File gitDir = new File(baseDir, ".git");
        if (gitDir.exists()) {
            return gitDir;
        }

        File topBaseDir = getTopLevelBaseDir(project);
        if (topBaseDir.getParentFile() != null) {
            topBaseDir = topBaseDir.getParentFile();
        }

        File parentDir = baseDir.getParentFile();
        while (parentDir.getAbsolutePath().startsWith(topBaseDir.getAbsolutePath())) {
            gitDir = new File(parentDir, ".git");
            if (gitDir.exists()) {
                return gitDir;
            }
            baseDir = parentDir;
            parentDir = baseDir.getParentFile();
        }

        return new File(baseDir, ".git");
    }

    private void addBuildJson(JarOutputStream jos, LocalDateTime buildTime) throws IOException {
        jos.putNextEntry(new JarEntry("META-INF/BUILD.json"));
        File gitDir = getGitDir(project);
        StringBuilder build = new StringBuilder();
        build.append("{\n");
        build.append("\t\"artifact\": \"").append(project.getGroupId()).append(':')
                .append(project.getArtifactId()).append(':').append(project.getVersion()).append("\",");
        build.append("\n\t\"buildTime\": \"").append(buildTime.format(TIME_FORMATTER)).append("\"");
        if (gitDir != null && gitDir.exists()) {
            RandomAccessFile head = new RandomAccessFile(new File(gitDir, "HEAD"), "r");
            head.seek(0);
            byte[] data = new byte[(int)head.length()];
            head.readFully(data);
            String refs = new String(data, StandardCharsets.UTF_8).trim();
            String branch;
            if (refs.startsWith("ref: ")) {
                refs = refs.substring(5);
                if (refs.startsWith("refs/heads/")) {
                    branch = refs.substring(11);
                } else {
                    branch = "detached";
                }
            } else {
                branch = "detached";
            }
            build.append(",\n\t\"branch\": \"").append(branch).append("\"");
        }
        build.append("\n}");
        jos.write(build.toString().getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }

    /**
     * 把 nested.jar 整个写进外层 jar 的 entryName 位置
     */
    public static void addNestedJar(JarOutputStream jos, Path nestedJar, String entryName) throws IOException {
        JarEntry entry = new JarEntry(entryName);
        entry.setTime(Files.getLastModifiedTime(nestedJar).toMillis());
        entry.setSize(Files.size(nestedJar));          // 重要:声明大小
        entry.setMethod(ZipEntry.DEFLATED);            // 压缩
        jos.putNextEntry(entry);
        Files.copy(nestedJar, jos);                    // 直接字节拷贝
        jos.closeEntry();
    }

    private Manifest buildManifestMf() {
        Manifest mf = new Manifest();
        Attributes attrs = mf.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Created-By", pluginArtifactId + "-" + pluginVersion);
        attrs.putValue("Build-Jdk-Spec", javaSpecVersion);

        List<Resource> resources = project.getResources();
        if (resources != null && !resources.isEmpty()) {
            List<String> excludes = new ArrayList<>();
            StringBuilder sb = new StringBuilder();
            for (Resource resource : resources) {
                File rdir = new File(resource.getDirectory());
                if (rdir.exists() && rdir.isDirectory()) {
                    File scanFile = new File(rdir, "edap-scan.json");
                    queryExcludeJar(scanFile, excludes, sb);
                }
            }
            Set<Artifact> artifacts = project.getArtifacts();
            sb.delete(0, sb.length());
            for (Artifact artifact : artifacts) {
                String artname = artifact.getGroupId() + ":" + artifact.getArtifactId();
                if (excludes.contains(artname)) {
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(artifact.getFile().getName());
                }
            }
            attrs.putValue("ProtoService-scan-excludes", sb.toString());
        }
        try {
            ByteArrayOutputStream bout = new ByteArrayOutputStream();
            mf.write(bout);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return mf;
    }

    private void queryExcludeJar(File scanFile, List<String> artifacts, StringBuilder sb) {
        if (!scanFile.exists()) {
            return;
        }
        sb.delete(0, sb.length());
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(scanFile), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            while (line != null) {
                sb.append(line).append('\n');
                line = reader.readLine();
            }
            String jsonStr = sb.toString();
            getLog().info("json:" + jsonStr);
            JsonObject json = Eson.parseJsonObject(jsonStr);
            getLog().info("json.containsKey(\"excludes\"):" + json.containsKey("excludes"));
            if (json.containsKey("excludes")) {
                Object obj = json.get("excludes");
                getLog().info("excludes obj:" + obj + ",obj instanceof JsonArray:" +
                        (obj instanceof JsonArray) + ",obj=" + obj.getClass().getName());
                if (obj != null && obj instanceof List) {
                    List jarray = (List) obj;
                    if (jarray == null || jarray.isEmpty()) {
                        return;
                    }
                    for (Object o : jarray) {
                        getLog().info("o=" + o);
                        artifacts.add(String.valueOf(o));
                    }
                }
            }
        } catch (IOException e) {
            getLog().warn("queryExcludeJar error", e);
        }
    }

    private void addMavenFiles(JarOutputStream jos) throws IOException {
        jos.putNextEntry(new JarEntry("META-INF/maven/" + project.getGroupId() + "/" +
                project.getArtifactId() + "/"));
        jos.closeEntry();

        String mavenPath = "META-INF/maven/" + project.getGroupId() + "/" + project.getArtifactId();
        String pomPropName = mavenPath + "/pom.properties";
        StringBuilder pomProps = new StringBuilder();
        pomProps.append("artifactId=").append(project.getArtifactId()).append("\r\n");
        pomProps.append("groupId=").append(project.getGroupId()).append("\r\n");
        pomProps.append("version=").append(project.getVersion()).append("\r\n");
        addEntry(jos, pomPropName, pomProps.toString().getBytes(StandardCharsets.UTF_8));

        String pomXml = mavenPath + "/pom.xml";
        addFile(jos, pomXml, Paths.get(project.getBasedir() + "/pom.xml"));
    }

    private static void addEntry(JarOutputStream jos, String name, byte[] content)
            throws IOException {
        if (!name.equals(JarFile.MANIFEST_NAME)) {   // manifest 由构造器处理
            jos.putNextEntry(new JarEntry(name));
            jos.write(content);
            jos.closeEntry();
        }
    }

    private static void addFile(JarOutputStream jos, String entryName, Path srcFile)
            throws IOException {
        jos.putNextEntry(new JarEntry(entryName));
        Files.copy(srcFile, jos);
        jos.closeEntry();
    }

    /**
     * 把 sourceDir 递归加到 jar。
     * @param jos         JarOutputStream
     * @param rootDir     递归的根(用于 relativize)
     * @param currentDir  当前正在处理的目录
     * @param prefixSlash jar 内的路径前缀,以 / 结尾
     * @param written     已写入的 entry 名集合,跨调用共享
     */
    private void addDirectoryRecursive(JarOutputStream jos,
                                       Path rootDir,
                                       Path currentDir,
                                       String prefixSlash,
                                       Set<String> written) throws IOException {
        // 显式栈模拟递归(防栈溢出),栈里放"待处理的目录"
        Deque<Path> stack = new ArrayDeque<>();
        stack.push(currentDir);

        while (!stack.isEmpty()) {
            Path dir = stack.pop();

            // 1. 写当前目录的占位 entry
            String dirRel = rootDir.relativize(dir).toString()
                    .replace(File.separatorChar, '/');
            String dirEntry = dirRel.isEmpty()
                    ? prefixSlash
                    : prefixSlash + dirRel + "/";
            if (dirEntry != null && dirEntry.trim().length() > 0) {
                if (written.add(dirEntry)) {
                    jos.putNextEntry(new JarEntry(dirEntry));
                    jos.closeEntry();
                }
            }

            // 2. 遍历子项:文件直接写,目录入栈
            List<Path> subDirs = new ArrayList<>();
            try (Stream<Path> children = Files.list(dir)) {
                children.sorted().forEach(child -> {
                    try {
                        if (Files.isDirectory(child)) {
                            subDirs.add(child);
                        } else {
                            String rel = rootDir.relativize(child).toString()
                                    .replace(File.separatorChar, '/');
                            String entryName = prefixSlash + rel;
                            if (entryName.startsWith("/")) {
                                entryName = entryName.substring(1);
                            }

                            if (written.add(entryName)) {
                                jos.putNextEntry(new JarEntry(entryName));
                                Files.copy(child, jos);
                                jos.closeEntry();
                            }
                        }
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                });
            }

            // 3. 子目录倒序入栈 → 出栈时正序处理(保持字典序)
            for (int i = subDirs.size() - 1; i >= 0; i--) {
                stack.push(subDirs.get(i));
            }
        }
    }

    private static String ensureTrailingSlash(String s) {
        String name = s.endsWith("/") ? s : s + "/";
        return name.startsWith("/")?name.substring(1):name;
    }
}
