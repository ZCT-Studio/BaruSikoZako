import groovy.json.JsonOutput
import io.github.zct_studio.barusikozako.buildlogic.CollectNotices
import io.github.zct_studio.barusikozako.buildlogic.JarMerge
import io.github.zct_studio.barusikozako.buildlogic.MinecraftSourcesPlugin
import io.github.zct_studio.barusikozako.buildlogic.PrepareFmlRuntime
import io.github.zct_studio.barusikozako.buildlogic.PrepareMojangClient
import io.github.zct_studio.barusikozako.buildlogic.PublishProductJar
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.file.RegularFile
import org.gradle.api.tasks.SourceSetContainer
import java.io.File
import java.util.Collections
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    java
    id("barusikozako.java17-library") apply false
    alias(libs.plugins.shadow) apply false
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }

val shared = rootProject.file("platforms/minecraft/src/main")
val compatibility = Properties().apply {
    load(providers.fileContents(rootProject.layout.projectDirectory.file("gradle/compatibility-targets.properties")).asText.get().reader())
}
val minecraft = parent!!.name.removePrefix("mc").replace('_', '.')
val gameParts = minecraft.split('.').map(String::toInt)
val supportsNeoBanner = gameParts[0] > 26 || gameParts[0] == 26 && gameParts.getOrElse(1) { 0 } >= 2
val targetLoader = name
val apiOnly = path.startsWith(":api:")
val modVersion = extra["modVersion"].toString()
val apiVersion = extra["apiVersion"].toString()
val minimumApiVersion = extra["minimumApiVersion"].toString()
val zstdVersion = extra["zstdVersion"].toString()
val versions = mapOf(targetLoader to requireNotNull(compatibility.getProperty("fml.runtime.$targetLoader.$minecraft")))
val fmlSource = rootProject.file("platforms/fml")
val legacyMinecraft = minecraft.startsWith("1.")
val forgeSrg = minecraft == "1.20.1"
val runtimeJava = if (forgeSrg) 17 else if (legacyMinecraft) 21 else 25
val synchronousSavedData = forgeSrg || minecraft == "1.21.1"
// NeoForge 26.4 的 FML 会验证模块描述符，裁剪后的 Commons Compress 必须先重定位并移除描述符。
val isolateBackendCommons = rootProject.hasProperty("mergeJars") || synchronousSavedData ||
    targetLoader == "forge" || (targetLoader == "neoforge" && minecraft == "26.4.1")
val buildTargets = MinecraftSourcesPlugin.load(project)
val ownComponents = listOf(":engine:mod-runtime", ":backends:spi", ":platforms:spi", ":engine:core")
val backendComponents = listOf(":backends:zstd")
val backendLibraries = configurations.create("backendLibraries") { isTransitive = false }
val hostLibraries = configurations.create("hostLibraries") { isTransitive = false }
val isolatedCommons = configurations.create("isolatedCommons") { isTransitive = false }
val legacyAsm = configurations.create("legacyAsm") {
    isCanBeConsumed = false
    isTransitive = false
}
val forgeMappingTools = configurations.create("forgeMappingTools") {
    isCanBeConsumed = false
    isTransitive = false
}
val clientRenamer = configurations.create("clientRenamer") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    add(hostLibraries.name, libs.snakeyaml)
    for (library in listOf(libs.zstd.jni, libs.jackson.core))
        add(backendLibraries.name, library)
    if (isolateBackendCommons) {
        // Forge 客户端和旧版服务端可能已加载另一份 Commons 模块，故 relocate 隔离。
        // codec 在 zip/tar 链路中零引用，不再打包；lang3 必须保留完整实现——绝不能用同包名
        // 的迷你 shim 替代，那会在游戏类加载器中顶掉本体依赖的 org.apache.commons.lang3.*；
        // commons-io 被 commons-compress 的 tar 类（CountingOutputStream、IOUtils 等）引用，需保留。
        add(isolatedCommons.name, libs.commons.compress)
        add(isolatedCommons.name, libs.commons.lang3)
        add(isolatedCommons.name, "commons-io:commons-io:2.20.0")
    } else {
        add(backendLibraries.name, libs.commons.compress)
        add(backendLibraries.name, libs.commons.lang3)
        add(backendLibraries.name, "commons-io:commons-io:2.20.0")
    }
    if (legacyMinecraft && !apiOnly) {
        add(clientRenamer.name, "net.minecraftforge:ForgeAutoRenamingTool:0.1.22:all")
        for (artifact in listOf("asm", "asm-analysis", "asm-commons", "asm-tree", "asm-util")) {
            add(legacyAsm.name, "org.ow2.asm:$artifact:9.10.1")
        }
    }
    if (forgeSrg && !apiOnly) {
        add(forgeMappingTools.name, "net.minecraftforge:srgutils:0.5.6")
    }
}

fun Jar.copyComponents(components: List<String>) {
    for (component in components) {
        val archive = project(component).tasks.named<Jar>("jar")
        dependsOn(archive)
        from(archive.flatMap { it.archiveFile }.map { zipTree(it) }) {
            include("io/github/zct_studio/barusikozako/**",
                "META-INF/barusikozako/gitignore/**")
        }
    }
}

fun Jar.loaderManifest(module: String, mixinConfig: String? = null) {
    manifest.attributes("Automatic-Module-Name" to module, "Implementation-Version" to archiveVersion.get())
    if (mixinConfig != null) manifest.attributes("MixinConfigs" to mixinConfig)
    from(rootProject.file("LICENSE")) { into("META-INF") }
}

fun metadata(loader: String, id: String, displayName: String, mixinConfig: String? = null): String = buildString {
    val neo = loader == "neoforge"
    val modernNeoArtwork = neo && supportsNeoBanner
    val version = when (id) {
        "barusikozako_api" -> apiVersion
        "barusikozako_backendzstd" -> zstdVersion
        else -> modVersion
    }
    if (!neo || legacyMinecraft || id != "barusikozako_api") {
        appendLine("modLoader=\"${if (id == "barusikozako_api") "lowcodefml" else "javafml"}\"")
        appendLine("loaderVersion=\"[1,)\"")
    }
    val allMetadata = rootProject.extra["productMetadata"] as Map<*, *>
    val info = when (id) {
        "barusikozako_api" -> allMetadata["api"]
        "barusikozako_backendzstd" -> (allMetadata["backend"] as Map<*, *>)["zstd"]
        else -> allMetadata["mod"]
    } as Map<*, *>
    fun quote(value: Any?) = JsonOutput.toJson(value.toString())
    appendLine("issueTrackerURL=${quote(info["issues"])}")
    appendLine("license=\"MPL-2.0\"")
    appendLine("[[mods]]")
    appendLine("modId=\"$id\"")
    appendLine("version=\"$version\"")
    appendLine("displayName=\"$displayName\"")
    appendLine("authors=${quote((info["authors"] as List<*>).joinToString(", "))}")
    appendLine("description=${quote(info["description"])}")
    appendLine("displayURL=${quote(info["homepage"])}")
    appendLine("modUrl=${quote(info["sources"])}")
    val artwork = if (!modernNeoArtwork && id == "barusikozako") "banner.png" else "icon.png"
    appendLine("${if (modernNeoArtwork) "iconFile" else "logoFile"}=\"$artwork\"")
    if (modernNeoArtwork && id == "barusikozako") appendLine("bannerFile=\"banner.png\"")
    if (!neo) appendLine("displayTest=\"IGNORE_SERVER_VERSION\"")
    fun dependency(on: String, range: String) {
        appendLine("[[dependencies.$id]]")
        appendLine("modId=\"$on\"")
        appendLine(if (neo) "type=\"required\"" else "mandatory=true")
        appendLine("versionRange=\"$range\"")
        appendLine("ordering=\"AFTER\"")
        appendLine("side=\"BOTH\"")
    }
    fun incompatible(on: String, range: String) {
        appendLine("[[dependencies.$id]]")
        appendLine("modId=\"$on\"")
        appendLine("type=\"incompatible\"")
        appendLine("versionRange=\"$range\"")
        appendLine("ordering=\"NONE\"")
        appendLine("side=\"BOTH\"")
    }
    dependency("minecraft", "[$minecraft]")
    dependency(loader, "[${versions.getValue(loader).removePrefix("$minecraft-")},)")
    if (id == "barusikozako_api") dependency("barusikozako", "[$modVersion,)")
    if (id == "barusikozako_backendzstd") dependency("barusikozako", "[$modVersion]")
    if (neo && id == "barusikozako" && minimumApiVersion.isNotBlank())
        incompatible("barusikozako_api", "(,$minimumApiVersion)")
    if (neo && mixinConfig != null) {
        appendLine("[[mixins]]")
        appendLine("config=\"$mixinConfig\"")
    }
}

fun metadataFile(task: String, filename: String, content: String): TaskProvider<Task> {
    val output = layout.buildDirectory.file("metadata/$task/$filename")
    return tasks.register(task) {
        inputs.property("content", content)
        outputs.file(output)
        doLast {
            output.get().asFile.apply { parentFile.mkdirs(); writeText(content, Charsets.UTF_8) }
        }
    }
}

fun notices(task: String, vararg libraries: Configuration) = tasks.register<CollectNotices>(task) {
    packagedLibraries.from(*libraries)
    manualNotices.set(rootProject.layout.projectDirectory.dir("platforms/fabric/third-party"))
    projectJars.set(emptySet())
    strict.set(true)
    collected.set(layout.buildDirectory.dir("collectedNotices/$task"))
}

val hostNotices = notices("collectHostNotices", hostLibraries)
val backendNotices = notices("collectBackendNotices", backendLibraries, isolatedCommons)

// 双击独立工作站：复用 :platforms:standalone 的 standalone.jar（仅含自身类）与 Java 17 编译的
// DoubleClickLauncher（不引用任何 Minecraft 类），让 forge/neoforge 模组 jar 也能 `java -jar` 双击运行。
val standaloneJar = project(":platforms:standalone").tasks.named("jar", org.gradle.jvm.tasks.Jar::class.java)
    .flatMap { it.archiveFile }
val standaloneLauncher = project(":platforms:standalone").extensions.getByType<SourceSetContainer>()
    .named("main").map { it.output }

fun jarJarMetadata(name: String, libraries: Configuration, nestedBackend: Provider<RegularFile>? = null): TaskProvider<Task> {
    val archive = nestedBackend
    val descriptors = libraries.incoming.artifacts.resolvedArtifacts
    val output = layout.buildDirectory.file("metadata/$name/jarjar/metadata.json")
    val content = descriptors.map { results ->
        val coordinates = results.map {
            val id = it.id.componentIdentifier as org.gradle.api.artifacts.component.ModuleComponentIdentifier
            listOf(id.group, id.module, id.version, it.file.name)
        }.sortedBy { it[3] }.toMutableList()
        if (archive != null) coordinates.add(listOf("barusikozako", "barusikozako_backendzstd", zstdVersion, archive.get().asFile.name))
        JsonOutput.toJson(mapOf("jars" to coordinates.map { (group, id, version, jar) ->
            mapOf("identifier" to mapOf("group" to group, "artifact" to id),
                "version" to mapOf("range" to "[$version]", "artifactVersion" to version),
                "path" to "META-INF/jarjar/$jar", "isObfuscated" to false)
        }))
    }
    return tasks.register("${name}JarJar") {
        if (archive != null) inputs.files(archive)
        inputs.property("metadata", content)
        outputs.file(output)
        doLast { output.get().asFile.apply { parentFile.mkdirs(); writeText(content.get(), Charsets.UTF_8) } }
    }
}

// —— 体积精简：重写 jarjar 依赖 jar，去掉冷门平台 native 库与非 tar 归档代码 ——
// 规则与 :platforms:fabric-zstd-package 保持一致。
val nativeStripPrefixes = listOf(
    "aix/", "freebsd/i386/",
    "linux/arm/", "linux/i386/", "linux/loongarch64/", "linux/mips64/",
    "linux/ppc64/", "linux/ppc64le/", "linux/riscv64/", "linux/s390x/",
    "win/x86/",
)
val compressStripPrefixes = listOf(
    "org/apache/commons/compress/harmony/",
    "org/apache/commons/compress/archivers/sevenz/",
    "org/apache/commons/compress/archivers/dump/",
    "org/apache/commons/compress/archivers/cpio/",
    "org/apache/commons/compress/archivers/arj/",
    "org/apache/commons/compress/archivers/ar/",
    "org/apache/commons/compress/archivers/jar/",
    "org/apache/commons/compress/archivers/examples/",
    "org/apache/commons/compress/compressors/",
    "org/apache/commons/compress/changes/",
)

fun stripJar(jar: File, prefixes: List<String>) {
    val tmp = File.createTempFile("barusikozako-strip", ".jar")
    ZipFile(jar).use { zin ->
        ZipOutputStream(tmp.outputStream()).use { zout ->
            for (entry in Collections.list(zin.entries())) {
                if (prefixes.any { entry.name.startsWith(it) }) continue
                val copy = ZipEntry(entry.name)
                copy.time = 0L
                zout.putNextEntry(copy)
                zin.getInputStream(entry).copyTo(zout)
                zout.closeEntry()
            }
        }
    }
    tmp.copyTo(jar, overwrite = true)
    tmp.delete()
}

fun stripIncludedJar(f: File) {
    when {
        f.name.startsWith("zstd-jni-") -> stripJar(f, nativeStripPrefixes)
        f.name.startsWith("commons-compress-") -> stripJar(f, compressStripPrefixes)
    }
}

fun Jar.attachLibraries(libraries: Any, descriptor: TaskProvider<Task>, nestedBackend: Provider<RegularFile>?) {
    from(descriptor) { into("META-INF/jarjar") }
    from(libraries) { into("META-INF/jarjar") }
    if (nestedBackend != null) {
        from(nestedBackend) { into("META-INF/jarjar") }
    }
}

// 合并目标下 Forge 与 NeoForge 共用一份后端 jar，避免同一后端在合并产物中重复出现
fun mergedBackendArchive(node: String): Provider<RegularFile> {
    val key = "mergedBackendJar$node"
    val inherited = rootProject.extensions.extraProperties.properties[key]
    if (inherited is Provider<*>) {
        @Suppress("UNCHECKED_CAST")
        return inherited as Provider<RegularFile>
    }
    val merged = rootProject.tasks.register<JarMerge>("mergeBackendJars$node") {
        for (loader in listOf("forge", "neoforge")) {
            inputJars.from(rootProject.project(":app:$node:$loader").tasks.named<Jar>("${loader}BackendJar")
                .flatMap { it.archiveFile })
        }
        outputJar.set(rootProject.layout.buildDirectory.file(
            "merged/barusikozako_backendzstd-$minecraft-$zstdVersion-merged.jar"))
    }.flatMap { it.outputJar }
    rootProject.extensions.extraProperties.set(key, merged)
    return merged
}

for ((loader, version) in versions) {
    val apiPath = ":api:${parent!!.name}:$loader"
    val runtimeProperty = "${loader}26ServerDir"
    val runtimeOverride = providers.gradleProperty(runtimeProperty).orNull
        ?: (extra["localTarget"] as Properties).getProperty(runtimeProperty)
    val runtimePath = ".gradle/fml-runtime/$minecraft/$loader-$version"
    val libraryDir = rootProject.file(runtimeOverride ?: runtimePath).resolve("libraries")
    val patchedJar = when {
        loader == "neoforge" && minecraft == "1.21.1" ->
            "net/neoforged/neoforge/$version/neoforge-$version-server.jar"
        loader == "neoforge" ->
            "net/neoforged/minecraft-server-patched/$version/minecraft-server-patched-$version.jar"
        else -> "net/minecraftforge/forge/$version/forge-$version-server.jar"
    }
    val patched = libraryDir.resolve(patchedJar)
    val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
    val runtimePreparation = if (runtimeOverride == null) {
        if (apiOnly) {
            val repository = if (loader == "neoforge") "https://maven.neoforged.net/releases/net/neoforged/neoforge"
                else "https://maven.minecraftforge.net/net/minecraftforge/forge"
            val offlineBuild = gradle.startParameter.isOffline
            val runtimeDirectory = rootProject.layout.projectDirectory.dir(runtimePath)
            tasks.register<PrepareFmlRuntime>("prepareFmlRuntime") {
                installerUrl.set("$repository/$version/$loader-$version-installer.jar")
                patchedJarPath.set("libraries/$patchedJar")
                overrideProperty.set(runtimeProperty)
                offline.set(offlineBuild)
                javaLauncher.set(launcher)
                this.runtimeDirectory.set(runtimeDirectory)
            }
        }
        listOf("$apiPath:prepareFmlRuntime")
    } else {
        if (apiOnly) {
            tasks.register("validateFmlRuntime") {
                doLast {
                    if (!patched.isFile) {
                        throw GradleException("Missing $patched. Set -P$runtimeProperty to the official " +
                            "$loader $version server directory or remove the override to let Gradle prepare it.")
                    }
                }
            }
        }
        listOf("$apiPath:validateFmlRuntime")
    }
    val otherLibraries = files(fileTree(libraryDir) {
        include("**/*.jar")
        exclude("**/*-bundled.jar", "**/*-unpacked.jar", "**/*-sources.jar", "**/*-installer.jar", "**/*-client.jar")
        if (forgeSrg) exclude("**/forge-$version-server.jar", "**/*-srg.jar", "**/*-slim.jar")
    }).builtBy(runtimePreparation)
    val srgTools = layout.buildDirectory.dir("forgeSrg")
    val mappings = srgTools.map { it.file("official-to-srg.tsrg") }
    val namedGame = srgTools.map { it.file("server-named.jar") }
    val namedClient = srgTools.map { it.file("client-named.jar") }
    val refmap = srgTools.map { it.file("barusikozako.refmap.json") }
    val obfuscatedClient = legacyMinecraft
    val mojangClientTask = if (!apiOnly) {
        val sharedKey = "prepareMojangClient_${minecraft.replace('.', '_')}"
        val existing = rootProject.extensions.extraProperties.properties[sharedKey]
        if (existing is TaskProvider<*>) {
            @Suppress("UNCHECKED_CAST")
            existing as TaskProvider<PrepareMojangClient>
        } else {
            val clientCacheDir = rootProject.layout.projectDirectory.dir(".gradle/fml-runtime/$minecraft/client")
            val created = rootProject.tasks.register<PrepareMojangClient>(sharedKey) {
                minecraftVersion.set(minecraft)
                needsMappings.set(obfuscatedClient)
                offline.set(gradle.startParameter.isOffline)
                cacheDirectory.set(clientCacheDir)
                clientJar.set(clientCacheDir.file("client.jar"))
                if (obfuscatedClient) {
                    clientMappings.set(clientCacheDir.file("client_mappings.txt"))
                }
            }
            rootProject.extensions.extraProperties.set(sharedKey, created)
            created
        }
    } else null
    val fartClasspath = files(legacyAsm, clientRenamer)
    val mappingLibraries = otherLibraries.filter { library ->
        library.name.startsWith("datafixerupper-") || library.name.startsWith("fastutil-") ||
            library.name.startsWith("guava-") || library.name.startsWith("brigadier-") ||
            library.name.startsWith("authlib-") || library.name.startsWith("joml-") ||
            library.name.startsWith("commons-lang3-") || library.name.startsWith("gson-")
    }
    val namedGameTask = if (forgeSrg && !apiOnly) {
        val mcp = "1.20.1-20230612.114412"
        val official = libraryDir.resolve("net/minecraft/server/$mcp/server-$mcp-mappings.txt")
        val vanilla = libraryDir.resolve("net/minecraft/server/$mcp/server-$mcp-slim.jar")
        val srg = libraryDir.resolve("de/oceanlabs/mcp/mcp_config/$mcp/mcp_config-$mcp-mappings-merged.txt")
        val source = fmlSource.resolve("tools/ForgeMappings.java")
        val compose = tasks.register<Exec>("composeForgeMappings") {
            dependsOn(runtimePreparation, mojangClientTask!!)
            val clientMap = mojangClientTask.flatMap { it.clientMappings }
            inputs.files(source, clientMap, official, srg)
            inputs.files(forgeMappingTools).withPropertyName("mappingToolClasspath")
            outputs.file(mappings)
            doFirst {
                mappings.get().asFile.parentFile.mkdirs()
                commandLine(launcher.get().executablePath.asFile, "-cp", forgeMappingTools.asPath, source,
                    clientMap.get().asFile, official, srg, mappings.get().asFile)
            }
        }
        tasks.register<JavaExec>("prepareNamedForgeCompileInput") {
            dependsOn(compose)
            javaLauncher.set(launcher)
            classpath = fartClasspath
            mainClass.set("net.minecraftforge.fart.Main")
            inputs.files(official, vanilla, mappingLibraries)
            outputs.file(namedGame)
            doFirst {
                args("--input", vanilla, "--output", namedGame.get().asFile,
                    "--names", official, "--reverse", "--threads", "2")
                args(mappingLibraries.map { "--lib=${it.absolutePath}" })
            }
        }
    } else null
    val namedClientTask = if (!apiOnly && obfuscatedClient && mojangClientTask != null) {
        val clientJar = mojangClientTask.flatMap { it.clientJar }
        val clientMap = mojangClientTask.flatMap { it.clientMappings }
        tasks.register<JavaExec>("prepareNamedClientCompileInput") {
            dependsOn(runtimePreparation, mojangClientTask)
            javaLauncher.set(launcher)
            classpath = fartClasspath
            mainClass.set("net.minecraftforge.fart.Main")
            inputs.files(clientMap, clientJar, mappingLibraries)
            outputs.file(namedClient)
            doFirst {
                namedClient.get().asFile.parentFile.mkdirs()
                args("--input", clientJar.get().asFile, "--output", namedClient.get().asFile,
                    "--names", clientMap.get().asFile, "--reverse", "--threads", "2")
                args(mappingLibraries.map { "--lib=${it.absolutePath}" })
            }
        }
    } else null
    val clientCompileInput = when {
        namedClientTask != null -> files(namedClient).builtBy(namedClientTask)
        mojangClientTask != null -> files(mojangClientTask.flatMap { it.clientJar }).builtBy(mojangClientTask)
        else -> files()
    }
    val serverClasspath = if (namedGameTask != null) {
        files(namedGame).builtBy(namedGameTask) + clientCompileInput + files(patched) + otherLibraries
    } else {
        files(patched) + clientCompileInput + otherLibraries
    }
    val toml = if (loader == "neoforge") "neoforge.mods.toml" else "mods.toml"
    val forgePack = if (loader == "forge") {
        // 格式范围与各版本 Forge 官方包一致，Forge 会在客户端和服务端读取此元数据
        val formats = when (minecraft) {
            "1.20.1" -> mapOf("pack_format" to 15)
            "1.21.1" -> mapOf("pack_format" to 48)
            "1.21.10" -> mapOf("min_format" to 88, "max_format" to 88)
            "1.21.11" -> mapOf("min_format" to listOf(94, 1), "max_format" to 94)
            "26.1.2" -> mapOf("min_format" to listOf(101, 1), "max_format" to 101)
            "26.2" -> mapOf("min_format" to listOf(107, 1), "max_format" to 107)
            "26.3" -> mapOf("min_format" to 121, "max_format" to 121)
            "26.4.1" -> mapOf("min_format" to 104, "max_format" to 129)
            else -> error("Missing Forge resource pack metadata for Minecraft $minecraft")
        }
        val pack = mapOf("description" to "BaruSikoZako resources") + formats
        metadataFile("forgePackMetadata", "pack.mcmeta", JsonOutput.toJson(mapOf("pack" to pack)))
    } else null
    if (apiOnly) {
        val api = sourceSets.main.get()
        api.java.srcDir(rootProject.file("api/shared/fml/src/${loader}Api/java"))
        api.compileClasspath += serverClasspath
        addCompileDependency(api, project(":api:common"))
        tasks.compileJava {
            options.release.set(runtimeJava)
            options.encoding = "UTF-8"
            options.compilerArgs.add("-proc:none")
        }
        evaluationDependsOn(":api:common")
        val apiMeta = metadataFile("${loader}ApiMetadata", toml, metadata(loader, "barusikozako_api", "BaruSikoZako API"))
        tasks.jar {
            if (forgePack != null) from(forgePack)
            from(rootProject.file("resource/barusikozako_api/icon.png"))
            archiveBaseName.set("barusikozako_api-$loader-$minecraft")
            from(apiMeta) { into("META-INF") }
            copyComponents(listOf(":api:common"))
            loaderManifest("io.github.zct_studio.barusikozako.api")
        }
        PublishProductJar.register(project, "publishApiProduct", "api", "barusikozako_api", "$loader$minecraft",
            tasks.jar.flatMap { it.archiveFile })
        continue
    }
    (ownComponents + backendComponents).forEach { evaluationDependsOn(it) }
    val main = sourceSets.create(loader) {
        compileClasspath += serverClasspath
    }
    val target = buildTargets.require(loader, minecraft)
    val mixinTask = MinecraftSourcesPlugin.configure(project, main, buildTargets, target, false, true)
    val platformVersionsDir = layout.buildDirectory.dir("generated/platformVersions")
    val platformVersions = tasks.register("${loader}PlatformVersions") {
        val output = platformVersionsDir
        val minimum = minimumApiVersion
        // 版本变了就必须重写常量，否则增量构建会留下旧的最低 API 版本
        inputs.property("minimumApiVersion", minimum)
        inputs.property("zstdVersion", zstdVersion)
        outputs.dir(output)
        doLast {
            val file = output.get().file("io/github/zct_studio/barusikozako/platform/PlatformVersions.java").asFile
            file.parentFile.mkdirs()
            file.writeText("""
                package io.github.zct_studio.barusikozako.platform;

                public final class PlatformVersions {
                    public static final String MINIMUM_API_VERSION = "$minimum";
                    public static final String ZSTD_VERSION = "$zstdVersion";
                    private PlatformVersions() {}
                }
            """.trimIndent() + "\n", Charsets.UTF_8)
        }
    }
    main.java.srcDir(platformVersions)
    val backend = sourceSets.create("${loader}Backend") {
        java.srcDir(fmlSource.resolve("src/${loader}Backend/java"))
        compileClasspath += serverClasspath + main.output
    }
    for (set in listOf(main, backend)) {
        tasks.named<JavaCompile>(set.compileJavaTaskName) {
            options.release.set(runtimeJava)
            options.encoding = "UTF-8"
            if (forgeSrg && set == main) {
                options.annotationProcessorPath = otherLibraries.filter {
                    it.name == "mixin-0.8.5.jar" || it.name.startsWith("gson-") ||
                        it.name.startsWith("guava-")
                } + legacyAsm
                inputs.file(mappings).withPathSensitivity(PathSensitivity.NONE)
                outputs.file(refmap)
                options.compilerArgs.addAll(listOf("-AdefaultObfuscationEnv=searge", "-AmappingTypes=tsrg",
                    "-AreobfTsrgFile=${mappings.get().asFile}", "-AoutRefMapFile=${refmap.get().asFile}"))
            } else options.compilerArgs.add("-proc:none")
        }
    }
    for (module in ownComponents + ":api:common") addCompileDependency(main, project(module))
    addCompileDependency(main, project(apiPath))
    for (module in backendComponents + ":backends:spi") addCompileDependency(backend, project(module))
    addCompileDependency(main, libs.snakeyaml)
    val backendMeta = metadataFile("${loader}BackendMetadata", toml, metadata(loader, "barusikozako_backendzstd", "BaruSikoZako Backend-Zstd (Bundled)"))
    val backendJarJar = jarJarMetadata("${loader}Backend", backendLibraries)
    // 精简 backendLibraries 里打包进 jarjar 的 jar（zstd-jni native 库、非 relocate 场景的 commons-compress）。
    val stripBackendLibraries = tasks.register("${loader}StripBackendLibraries") {
        val outDir = layout.buildDirectory.dir("strippedBackend")
        inputs.files(backendLibraries)
        outputs.dir(outDir)
        doLast {
            val dir = outDir.get().asFile
            project.sync {
                from(backendLibraries)
                into(dir)
            }
            backendLibraries.forEach { jar ->
                val target = File(dir, jar.name)
                stripIncludedJar(target)
            }
        }
    }
    val strippedBackendLibraries = stripBackendLibraries.map { it.outputs.files }
    val backendJar = tasks.register("${loader}BackendJar",
        if (isolateBackendCommons) ShadowJar::class.java else Jar::class.java) {
        if (forgePack != null) from(forgePack)
        from(rootProject.file("resource/barusikozako_backendzstd/icon.png"))
        archiveBaseName.set("barusikozako_backendzstd-$loader-$minecraft")
        archiveVersion.set(zstdVersion)
        from(backend.output)
        from(backendMeta) { into("META-INF") }
        copyComponents(backendComponents)
        loaderManifest("io.github.zct_studio.barusikozako.zstd")
        attachLibraries(strippedBackendLibraries, backendJarJar, null)
        from(backendNotices.flatMap { it.collected }) { into("META-INF/third-party") }
        if (this is ShadowJar) {
            configurations.set(listOf(isolatedCommons))
            for (pkg in listOf("org.apache.commons.compress", "org.apache.commons.codec",
                               "org.apache.commons.io", "org.apache.commons.lang3")) {
                relocate(pkg, pkg.replace("org.apache.commons", "io.github.zct_studio.barusikozako.zstd.internal.commons"))
            }
            exclude("module-info.class", "META-INF/versions/**/module-info.class")
            // 裁剪 commons-compress 非 tar 归档代码（relocate 前的原始路径）。
            compressStripPrefixes.forEach { exclude("${it}**") }
            if (forgeSrg) {
                // 这些 Commons jar 仅具有版本化模块描述符，已在上面删除
                addMultiReleaseAttribute.set(false)
            } else manifest.attributes("Multi-Release" to true)
        }
    }
    val descriptor = metadataFile("${loader}BundledMetadata", toml, metadata(loader, "barusikozako", "BaruSikoZako", target.mixinConfigName()))
    // 合并目标且 Forge/NeoForge 同时参与构建时，两者嵌入同一份合并后端
    val node = parent!!.name
    val backendArchive = if (rootProject.hasProperty("mergeJars") && target.merged &&
        listOf("forge", "neoforge").all { rootProject.findProject(":app:$node:$it") != null }) {
        mergedBackendArchive(node)
    } else backendJar.flatMap { it.archiveFile }
    val jarJar = jarJarMetadata("${loader}Bundled", hostLibraries, backendArchive)
    val named = tasks.register<Jar>("${loader}BundledJar") {
        if (forgePack != null) from(forgePack)
        from(rootProject.file("resource/barusikozako/icon.png"))
        from(rootProject.file("resource/barusikozako/lang")) { into("assets/barusikozako/lang") }
        from(rootProject.file("resource/barusikozako/banner.png"))
        archiveBaseName.set("barusikozako-$loader-$minecraft")
        if (forgeSrg) {
            destinationDirectory.set(srgTools.map { it.dir("named") })
            from(refmap)
        }
        from(main.output)
        from(shared.resolve("resources")) { exclude("barusikozako.mixins.json") }
        if (mixinTask != null) from(mixinTask)
        from(descriptor) { into("META-INF") }
        copyComponents(ownComponents)
        loaderManifest("barusikozako", if (loader == "forge") target.mixinConfigName() else null)
        // 双击独立工作站：声明 Main-Class，嵌套 standalone 运行包，并把 Java 17 编译的引导类打进顶层。
        manifest.attributes("Main-Class" to "io.github.zct_studio.barusikozako.fabric.DoubleClickLauncher")
        from(standaloneJar) {
            into("META-INF/standalone")
            rename { "standalone.jar" }
        }
        from(standaloneLauncher) {
            include("io/github/zct_studio/barusikozako/fabric/DoubleClickLauncher*.class")
        }
        attachLibraries(hostLibraries, jarJar, backendArchive)
        from(hostNotices.flatMap { it.collected }) { into("META-INF/third-party") }
    }
    val (source, producer) = if (forgeSrg) {
        val output = layout.buildDirectory.dir("libs").flatMap { dir -> named.flatMap { it.archiveFileName }.map { dir.file(it) } }
        val remap = tasks.register<JavaExec>("${named.name}Srg") {
            javaLauncher.set(launcher)
            classpath = fartClasspath
            mainClass.set("net.minecraftforge.fart.Main")
            val input = named.flatMap { it.archiveFile }
            inputs.files(input, mappings, namedGame, namedClient, mappingLibraries)
            outputs.file(output)
            doFirst {
                args("--input", input.get().asFile, "--output", output.get().asFile, "--names", mappings.get().asFile,
                    "--lib", namedGame.get().asFile, "--lib", namedClient.get().asFile, "--threads", "2")
                args(mappingLibraries.map { "--lib=${it.absolutePath}" })
            }
        }
        output to remap
    } else named.flatMap { it.archiveFile } to named
    val product = PublishProductJar.register(project, "publishBundledProduct", "mod", "barusikozako", "$loader$minecraft", source)
        .also { it.configure { dependsOn(producer) } }
    tasks.register("${loader}Dist") { dependsOn(product) }
}

fun addCompileDependency(sourceSet: SourceSet, dependency: Any) {
    dependencies.add(sourceSet.compileOnlyConfigurationName, dependency)
}

if (!apiOnly) {
    tasks.jar { enabled = false }
    tasks.assemble { dependsOn("${targetLoader}Dist") }
}
