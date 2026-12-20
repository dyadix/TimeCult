import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.SftpException
import java.io.File
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties
import javax.inject.Inject

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("com.github.mwiede:jsch:2.28.9")
    }
}

plugins {
    java
    application
}

group = "net.sf.timecult"

val mainDir = layout.projectDirectory.dir("main")
val mainVersionNumberFile = mainDir.file("version.number")
val mainBuildNumberFile = mainDir.file("build.number")
val appName = "timecult"
val appFileName = "$appName.jar"
val distDir = layout.buildDirectory.dir("dist")
val artifactsDir = layout.buildDirectory.dir("artifacts")
val docDir = layout.buildDirectory.dir("doc")
val javadocDir = layout.buildDirectory.dir("doc/java")
val docTempDir = layout.buildDirectory.dir("tmp/doc")
// main/-relative staging paths expected by main/launch4j.xml and main/timecult-win32.iss
val winDistDir = mainDir.dir("dist")
val winTempDir = mainDir.dir("build/temp")

val currentOsName: String = System.getProperty("os.name").lowercase(Locale.ROOT)
val currentOsArch: String = System.getProperty("os.arch")
val isOsWindows: Boolean = currentOsName.contains("win")
val isOsLinux: Boolean = !isOsWindows && File.separatorChar == '/'

fun loadPropertiesFile(file: File): Properties =
    Properties().apply {
        if (file.exists()) {
            file.inputStream().use { load(it) }
        }
    }

val versionProperties = loadPropertiesFile(mainVersionNumberFile.asFile)
val majorVersion: String = versionProperties.getProperty("major")?.trim()
    ?: throw GradleException("Missing 'major' property in ${mainVersionNumberFile.asFile}")
val minorVersion: String = versionProperties.getProperty("minor")?.trim()
    ?: throw GradleException("Missing 'minor' property in ${mainVersionNumberFile.asFile}")

version = "$majorVersion.$minorVersion"

// Evaluated lazily so tasks running after updateBuildNumber observe the updated build number
val buildNumber: Provider<String> = providers.provider {
    loadPropertiesFile(mainBuildNumberFile.asFile).getProperty("build.number")?.trim() ?: "0"
}
val buildDateToday: Provider<String> = providers.provider {
    LocalDate.now().format(DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH))
}
val buildStamp: Provider<String> = providers.provider {
    "$appName-$majorVersion.$minorVersion-${buildNumber.get()}"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

application {
    mainClass.set("net.sf.timecult.TimeTracker")
}

val localBuildProperties: Provider<Map<String, String>> =
    providers.fileContents(layout.projectDirectory.file("main/local.build.properties"))
        .asText
        .map { content ->
            val loaded = Properties()
            content.reader().use { loaded.load(it) }
            buildMap {
                loaded.stringPropertyNames().forEach { key ->
                    val value = loaded.getProperty(key)?.trim()
                    if (!value.isNullOrEmpty()) {
                        put(key, value)
                    }
                }
            }
        }
        .orElse(emptyMap())

fun envProperty(name: String): Provider<String> =
    providers.gradleProperty(name)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .orElse(
            localBuildProperties.flatMap { props ->
                providers.provider { props[name] }
            }
        )

// Environment-specific properties loaded from Gradle properties with fallback to main/local.build.properties
val deployDir: Provider<String> = envProperty("deploy.dir")
val launch4jDir: Provider<String> = envProperty("launch4j.dir")
val innosetupDir: Provider<String> = envProperty("innosetup.dir")
val jreDir: Provider<String> = envProperty("jre.dir")
val aurigadocDir: Provider<String> = envProperty("aurigadoc.dir")
val sfUser: Provider<String> = envProperty("sf.user")
val sfPass: Provider<String> = envProperty("sf.pass")

fun detectSwtPlatform(): String {
    val osName = System.getProperty("os.name").lowercase(Locale.ROOT)
    val osArch = System.getProperty("os.arch").lowercase(Locale.ROOT)
    val arch = when {
        osArch.contains("aarch64") || osArch.contains("arm64") -> "aarch64"
        osArch.contains("ppc64le") -> "ppc64le"
        else -> "x86_64"
    }
    return when {
        osName.contains("win") -> "win32.win32.$arch"
        osName.contains("mac") || osName.contains("darwin") -> "cocoa.macosx.$arch"
        else -> "gtk.linux.$arch"
    }
}

val swtPlatform: String = providers.gradleProperty("swtPlatform")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .orElse(providers.provider { detectSwtPlatform() })
    .get()

val swtVersion = "3.123.0"

repositories {
    mavenCentral()
}

configurations.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("org.eclipse.platform:org.eclipse.swt.\${osgi.platform}"))
            .using(module("org.eclipse.platform:org.eclipse.swt.$swtPlatform:$swtVersion"))
            .because("Resolve Eclipse SWT platform fragment for $swtPlatform")
    }
}

dependencies {
    implementation("org.eclipse.platform:org.eclipse.swt.$swtPlatform:$swtVersion")
    implementation("xmlenc:xmlenc:0.52")
    implementation("com.itextpdf:itextpdf:5.0.6")
    testImplementation("junit:junit:4.13.2")
}

// Migrates Ant targets: test-build-number-update + update-build-number
abstract class UpdateBuildNumberTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val resourcesDir: DirectoryProperty

    @get:Internal
    abstract val buildNumberFile: RegularFileProperty

    @Internal
    fun isUpdateRequired(): Boolean {
        val target = buildNumberFile.get().asFile
        if (!target.exists()) return true
        val targetModified = target.lastModified()
        return hasNewerFile(sourceDir.get().asFile, targetModified) ||
            hasNewerFile(resourcesDir.get().asFile, targetModified)
    }

    private fun hasNewerFile(dir: File, thresholdMillis: Long): Boolean {
        if (!dir.exists()) return false
        return dir.walkTopDown().any { it.isFile && it.lastModified() > thresholdMillis }
    }

    @TaskAction
    fun update() {
        val target = buildNumberFile.get().asFile
        val props = Properties()
        if (target.exists()) {
            target.inputStream().use { props.load(it) }
        }
        val current = props.getProperty("build.number")?.trim()?.toIntOrNull() ?: 0
        val next = current + 1
        val timestamp = ZonedDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME)
        target.writeText(
            "#Build Number for TimeCult. Do not edit!\n" +
                "#$timestamp\n" +
                "build.number=$next\n",
            Charsets.ISO_8859_1
        )
        logger.lifecycle("Updated build.number to $next in ${target.name}")
    }
}

// Migrates Ant target: localize (replaces removed JDK native2ascii)
abstract class LocalizePropertiesTask : DefaultTask() {
    @get:InputFiles
    @get:SkipWhenEmpty
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cp1251Files: ConfigurableFileCollection

    @get:Internal
    abstract val sourceRoot: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun localize() {
        val rootDir = sourceRoot.get().asFile
        val destDir = outputDir.get().asFile
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        destDir.mkdirs()

        val cp1251 = Charset.forName("Cp1251")
        cp1251Files.files.sortedBy { it.path }.forEach { srcFile ->
            val relativePath = srcFile.relativeTo(rootDir).path
                .replace(File.separatorChar, '/')
                .removeSuffix(".cp1251") + ".properties"
            val targetFile = File(destDir, relativePath)
            targetFile.parentFile.mkdirs()

            val escaped = buildString {
                srcFile.bufferedReader(cp1251).useLines { lines ->
                    lines.forEach { line ->
                        for (ch in line) {
                            if (ch.code > 0x7F) {
                                append("\\u%04x".format(ch.code))
                            } else {
                                append(ch)
                            }
                        }
                        append('\n')
                    }
                }
            }
            targetFile.writeText(escaped, Charsets.US_ASCII)
        }
    }
}

// Migrates Ant target: appinfo
abstract class GenerateAppInfoTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val versionFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val buildNumberFile: RegularFileProperty

    @get:Input
    abstract val buildDate: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val vProps = Properties().apply {
            versionFile.get().asFile.inputStream().use { load(it) }
        }
        val bProps = Properties().apply {
            buildNumberFile.get().asFile.inputStream().use { load(it) }
        }
        val major = vProps.getProperty("major")?.trim()
            ?: throw GradleException("Missing 'major' in ${versionFile.get().asFile}")
        val minor = vProps.getProperty("minor")?.trim()
            ?: throw GradleException("Missing 'minor' in ${versionFile.get().asFile}")
        val build = bProps.getProperty("build.number")?.trim() ?: "0"

        val outFile = outputDir.file("net/sf/timecult/appinfo.properties").get().asFile
        outFile.parentFile.mkdirs()
        val timestamp = ZonedDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME)
        outFile.writeText(
            "#$timestamp\n" +
                "appname=TimeCult\n" +
                "author=rvishnyakov\n" +
                "eMail=dyadix@gmail.com\n" +
                "majorVersion=$major\n" +
                "minorVersion=$minor\n" +
                "versionType=Beta\n" +
                "build=$build\n" +
                "buildDate=${buildDate.get()}\n",
            Charsets.ISO_8859_1
        )
    }
}

val updateBuildNumber = tasks.register<UpdateBuildNumberTask>("updateBuildNumber") {
    group = "build"
    description = "Increments main/build.number when main/src or main/resources has newer files"
    sourceDir.set(mainDir.dir("src"))
    resourcesDir.set(mainDir.dir("resources"))
    buildNumberFile.set(mainBuildNumberFile)
    onlyIf { isUpdateRequired() }
}

val localize = tasks.register<LocalizePropertiesTask>("localize") {
    group = "build"
    description = "Converts main/resources/**/*.cp1251 files into ASCII \\uXXXX-escaped .properties"
    sourceRoot.set(mainDir.dir("resources"))
    cp1251Files.from(fileTree(mainDir.dir("resources")) { include("**/*.cp1251") })
    outputDir.set(layout.buildDirectory.dir("generated/resources/localize"))
}

val appinfo = tasks.register<GenerateAppInfoTask>("appinfo") {
    group = "build"
    description = "Generates net/sf/timecult/appinfo.properties from version.number and build.number"
    dependsOn(updateBuildNumber)
    versionFile.set(mainVersionNumberFile)
    buildNumberFile.set(mainBuildNumberFile)
    buildDate.set(buildDateToday)
    outputDir.set(layout.buildDirectory.dir("generated/resources/appinfo"))
}

val localizedPropertyExcludes: List<String> = fileTree(mainDir.dir("resources")) {
    include("**/*.cp1251")
}.files.map { file ->
    file.relativeTo(mainDir.dir("resources").asFile).path
        .replace(File.separatorChar, '/')
        .removeSuffix(".cp1251") + ".properties"
}

sourceSets {
    main {
        java.setSrcDirs(listOf("main/src"))
        resources {
            setSrcDirs(listOf("main/resources"))
            include(
                "**/*.png",
                "**/*.gif",
                "**/*.properties",
                "**/*.html",
                "**/*.ttf",
                "**/*.ico"
            )
            exclude(
                "**/*.cp1251",
                "**/*.svg",
                "**/*.bmp",
                "net/sf/timecult/appinfo.properties"
            )
            exclude(localizedPropertyExcludes)
        }
    }
    test {
        java.setSrcDirs(listOf("main/test"))
    }
}

tasks.processResources {
    from(localize)
    from(appinfo)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.isDebug = true
}

tasks.named<JavaCompile>("compileJava") {
    dependsOn(updateBuildNumber)
}

val runtimeManifestClassPath: Provider<String> = configurations.runtimeClasspath.map { config ->
    config.files
        .sortedBy { it.name }
        .joinToString(" ") { "lib/${it.name}" }
}

// Migrates Ant targets: manifest + jar step of package
tasks.jar {
    archiveFileName.set(appFileName)
    inputs.property("manifestClassPath", runtimeManifestClassPath)
    doFirst {
        manifest {
            attributes(
                "Built-By" to "rvishnyakov",
                "Main-Class" to "net.sf.timecult.TimeTracker",
                "Class-Path" to runtimeManifestClassPath.get()
            )
        }
    }
}

// Migrates Ant target: package
val packageApp = tasks.register<Sync>("packageApp") {
    group = "distribution"
    description = "Stages timecult.jar, runtime libraries, licenses, and text files into build/dist"
    into(distDir)
    from(tasks.jar)
    into("lib") {
        from(configurations.runtimeClasspath) {
            filePermissions {
                unix("0644")
            }
        }
        from(mainDir.dir("lib")) {
            include("*.txt", "*.TXT")
        }
    }
    from(mainDir) {
        include("*.txt", "*.TXT")
    }
    from(mainDir.dir("lib")) {
        include("*.dll")
        exclude("swt*.dll")
    }
}

// Migrates Ant target: deploy
val deploy = tasks.register<Copy>("deploy") {
    group = "distribution"
    description = "Copies packaged timecult.jar to deploy.dir"
    dependsOn(packageApp)
    from(distDir) {
        include(appFileName)
    }
    into(
        providers.provider {
            val targetPath = deployDir.orNull ?: throw GradleException(
                "Property 'deploy.dir' must be set (via -Pdeploy.dir=..., gradle.properties, or main/local.build.properties) to run 'deploy'."
            )
            file(targetPath)
        }
    )
}

// Migrates Ant target: copy-jre
abstract class CopyJreTask : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val jreDirPath: Property<String>

    @get:OutputDirectory
    abstract val targetJreDir: DirectoryProperty

    @get:Inject
    abstract val fsOps: FileSystemOperations

    @TaskAction
    fun copyJre() {
        val rawPath = jreDirPath.orNull?.trim()
        if (rawPath.isNullOrEmpty()) {
            throw GradleException(
                "Property 'jre.dir' must be set (via -Pjre.dir=..., gradle.properties, or main/local.build.properties) to run 'copyJre'."
            )
        }
        val srcDir = File(rawPath)
        if (!srcDir.isDirectory) {
            throw GradleException("Configured 'jre.dir' does not exist or is not a directory: ${srcDir.absolutePath}")
        }
        fsOps.sync {
            from(srcDir)
            into(targetJreDir.get().asFile)
        }
    }
}

// Migrates Ant target: launcher
abstract class BuildLauncherTask : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val launch4jDirPath: Property<String>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagedDistDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val configFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val iconFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val splashFile: RegularFileProperty

    @get:Internal
    abstract val workingDir: DirectoryProperty

    @get:Internal
    abstract val windowsDistDir: DirectoryProperty

    @get:OutputFile
    abstract val outputExe: RegularFileProperty

    @get:Inject
    abstract val fsOps: FileSystemOperations

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun buildLauncher() {
        val rawPath = launch4jDirPath.orNull?.trim()
        if (rawPath.isNullOrEmpty()) {
            throw GradleException(
                "Property 'launch4j.dir' must be set (via -Plaunch4j.dir=..., gradle.properties, or main/local.build.properties) to run 'launcher'."
            )
        }
        val l4jHome = File(rawPath)
        val l4jJar = File(l4jHome, "launch4j.jar")
        if (!l4jJar.isFile) {
            throw GradleException("Could not find launch4j.jar in launch4j.dir: ${l4jHome.absolutePath}")
        }

        val targetDist = windowsDistDir.get().asFile
        targetDist.mkdirs()
        // Mirror build/dist into main/dist (preserving jre/**) so main/launch4j.xml and
        // main/timecult-win32.iss can use their existing main/-relative dist/ paths unchanged.
        fsOps.sync {
            from(stagedDistDir.get().asFile)
            into(targetDist)
            preserve {
                include("jre/**")
            }
        }

        val libDir = File(l4jHome, "lib")
        val libJars = libDir.listFiles { file -> file.isFile && file.name.endsWith(".jar") }?.toList().orEmpty()
        val l4jClasspath = listOf(l4jJar) + libJars

        execOps.javaexec {
            workingDir = this@BuildLauncherTask.workingDir.get().asFile
            classpath(l4jClasspath)
            mainClass.set("net.sf.launch4j.Main")
            args(configFile.get().asFile.name)
        }

        val exe = outputExe.get().asFile
        if (!exe.isFile) {
            throw GradleException("Launch4j completed without producing expected launcher executable: ${exe.absolutePath}")
        }
    }
}

// Migrates Ant target: gen-iss-version-info
abstract class GenerateIssVersionInfoTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val versionFile: RegularFileProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val vProps = Properties().apply {
            versionFile.get().asFile.inputStream().use { load(it) }
        }
        val major = vProps.getProperty("major")?.trim()
            ?: throw GradleException("Missing 'major' in ${versionFile.get().asFile}")
        val minor = vProps.getProperty("minor")?.trim()
            ?: throw GradleException("Missing 'minor' in ${versionFile.get().asFile}")

        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            "[Setup]\n" +
                "AppVerName=TimeCult $major.$minor\n" +
                "VersionInfoVersion=$major.$minor\n",
            Charsets.UTF_8
        )
    }
}

// Migrates Ant target: winsetup
abstract class BuildWinSetupTask : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val innosetupDirPath: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val issScript: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val versionIssFile: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val windowsDistDir: DirectoryProperty

    @get:Internal
    abstract val workingDir: DirectoryProperty

    @get:OutputFile
    abstract val outputExe: RegularFileProperty

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun buildSetup() {
        val rawPath = innosetupDirPath.orNull?.trim()
        if (rawPath.isNullOrEmpty()) {
            throw GradleException(
                "Property 'innosetup.dir' must be set (via -Pinnosetup.dir=..., gradle.properties, or main/local.build.properties) to run 'winsetup'."
            )
        }
        val isccHome = File(rawPath)
        val isccExe = listOf(File(isccHome, "ISCC.exe"), File(isccHome, "ISCC"))
            .firstOrNull { it.isFile }
            ?: throw GradleException("Could not find ISCC executable in innosetup.dir: ${isccHome.absolutePath}")

        val outFile = outputExe.get().asFile
        val outDir = outFile.parentFile
        outDir.mkdirs()

        execOps.exec {
            workingDir = this@BuildWinSetupTask.workingDir.get().asFile
            executable = isccExe.absolutePath
            args(
                "/O${outDir.absolutePath}",
                "/F${outFile.nameWithoutExtension}",
                issScript.get().asFile.name
            )
        }
    }
}

// Migrates Ant target: linux-dist
val linuxDist = tasks.register<Tar>("linuxDist") {
    group = "distribution"
    description = "Builds the Linux .tar.gz distribution archive in build/artifacts"
    onlyIf { isOsLinux }
    dependsOn(packageApp)
    destinationDirectory.set(artifactsDir)
    archiveFileName.set(buildStamp.map { "$it-linux.tar.gz" })
    compression = Compression.GZIP
    includeEmptyDirs = false

    val archiveRoot = "TimeCult-$majorVersion.$minorVersion"
    into(archiveRoot) {
        from(packageApp)
        from(mainDir.file("timecult.ico"))
        from(mainDir.file("linux/timecult.sh")) {
            filePermissions {
                unix("0555")
            }
        }
    }
}

// Migrates Ant target: copy-jre
val copyJre = tasks.register<CopyJreTask>("copyJre") {
    group = "distribution"
    description = "Copies the bundled Windows JRE from jre.dir into main/dist/jre"
    onlyIf { isOsWindows }
    jreDirPath.set(jreDir)
    targetJreDir.set(winDistDir.dir("jre"))
}

// Migrates Ant target: launcher
val launcher = tasks.register<BuildLauncherTask>("launcher") {
    group = "distribution"
    description = "Builds the Windows launcher executable via Launch4j using main/launch4j.xml"
    dependsOn(packageApp, copyJre)
    onlyIf { isOsWindows }
    launch4jDirPath.set(launch4jDir)
    stagedDistDir.set(distDir)
    configFile.set(mainDir.file("launch4j.xml"))
    iconFile.set(mainDir.file("timecult.ico"))
    splashFile.set(mainDir.file("resources/net/sf/timecult/images/splash.bmp"))
    workingDir.set(mainDir)
    windowsDistDir.set(winDistDir)
    outputExe.set(winDistDir.file("$appName.exe"))
}

// Migrates Ant target: win-dist
val winDist = tasks.register<Zip>("winDist") {
    group = "distribution"
    description = "Builds the Windows portable .zip distribution archive in build/artifacts"
    onlyIf { isOsWindows }
    dependsOn(launcher)
    destinationDirectory.set(artifactsDir)
    archiveFileName.set(buildStamp.map { "$it-win-$currentOsArch-portable.zip" })
    into(buildStamp) {
        from(winDistDir)
    }
}

// Migrates Ant target: gen-iss-version-info
val genIssVersionInfo = tasks.register<GenerateIssVersionInfoTask>("genIssVersionInfo") {
    group = "distribution"
    description = "Generates main/build/temp/version.iss for InnoSetup"
    dependsOn(updateBuildNumber)
    onlyIf { isOsWindows }
    versionFile.set(mainVersionNumberFile)
    outputFile.set(winTempDir.file("version.iss"))
}

// Migrates Ant target: winsetup
val winsetup = tasks.register<BuildWinSetupTask>("winsetup") {
    group = "distribution"
    description = "Builds the Windows installer via InnoSetup (ISCC) using main/timecult-win32.iss"
    dependsOn(launcher, genIssVersionInfo)
    onlyIf { isOsWindows }
    innosetupDirPath.set(innosetupDir)
    issScript.set(mainDir.file("timecult-win32.iss"))
    versionIssFile.set(genIssVersionInfo.flatMap { it.outputFile })
    windowsDistDir.set(winDistDir)
    workingDir.set(mainDir)
    outputExe.set(artifactsDir.flatMap { dir -> buildStamp.map { stamp -> dir.file("$stamp-win-x64-setup.exe") } })
}

// Migrates Ant target: dist
val dist = tasks.register("dist") {
    group = "distribution"
    description = "Builds the OS-specific distribution package (linuxDist on Linux/Unix, winDist on Windows)"
    if (isOsLinux) {
        dependsOn(linuxDist)
    }
    if (isOsWindows) {
        dependsOn(winDist)
    }
}

// Migrates Ant target: source-package
val sourcePackage = tasks.register<Zip>("sourcePackage") {
    group = "distribution"
    description = "Creates the source archive in build/artifacts"
    dependsOn(updateBuildNumber)
    destinationDirectory.set(artifactsDir)
    archiveFileName.set(buildStamp.map { "$it-src.zip" })

    from(layout.projectDirectory) {
        include(
            "build.gradle.kts",
            "settings.gradle.kts",
            "gradle.properties",
            "gradlew.bat",
            "README.md",
            "gradle/wrapper/**"
        )
    }
    from(layout.projectDirectory.file("gradlew")) {
        filePermissions {
            unix("0755")
        }
    }

    into("main") {
        from(mainDir) {
            include(
                "build.number",
                "build.properties",
                "build.xml",
                "changelog.txt",
                "gpl.txt",
                "launch4j.xml",
                "readme.txt",
                "timecult.ico",
                "timecult-win32.iss",
                "version.number",
                "wiz_icon.bmp",
                "wiz_image.bmp"
            )
        }
        listOf("src", "resources", "test", "lib", "tools", "doc", "linux").forEach { subDir ->
            into(subDir) {
                from(mainDir.dir(subDir)) {
                    exclude("**/CVS", "**/CVS/**")
                }
            }
        }
    }
}

// Migrates Ant target: javadoc
tasks.javadoc {
    group = "documentation"
    description = "Generates Java documentation into build/doc/java"
    setDestinationDir(javadocDir.get().asFile)
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        charSet = "UTF-8"
        isUse = true
        memberLevel = JavadocMemberLevel.PACKAGE
        windowTitle = "TimeCult"
        bottom = "Copyright (c) R.Vishnyakov, 2005-2012"
        // Legacy Javadoc comments (2005-2012) contain raw email angle brackets and old package @see links
        addBooleanOption("Xdoclint:none", true)
    }
}

// Migrates Ant target: dm2help
abstract class GenerateManualTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val docSrcDir: DirectoryProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val gplFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val docmcJar: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val docmcLibDir: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val aurigadocDirPath: Property<String>

    @get:Internal
    abstract val tempDir: DirectoryProperty

    @get:OutputDirectory
    abstract val docOutDir: DirectoryProperty

    @get:Nested
    abstract val javaLauncher: Property<JavaLauncher>

    @get:Inject
    abstract val fsOps: FileSystemOperations

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun generateManual() {
        val rawAurigaPath = aurigadocDirPath.orNull?.trim()
        if (rawAurigaPath.isNullOrEmpty()) {
            throw GradleException(
                "Property 'aurigadoc.dir' must be set (via -Paurigadoc.dir=..., gradle.properties, or main/local.build.properties) to run '$name'."
            )
        }
        val aurigaHome = File(rawAurigaPath)
        if (!aurigaHome.isDirectory) {
            throw GradleException("Configured 'aurigadoc.dir' does not exist or is not a directory: ${aurigaHome.absolutePath}")
        }

        val aurigaBinDir = File(aurigaHome, "bin")
        val aurigaLibDir = File(aurigaHome, "lib")
        val aurigaClasspath = buildList {
            if (aurigaBinDir.isDirectory) {
                add(aurigaBinDir)
            }
            if (aurigaLibDir.isDirectory) {
                aurigaLibDir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                    .sortedBy { it.path }
                    .forEach { add(it) }
            }
        }
        if (aurigaClasspath.isEmpty()) {
            throw GradleException(
                "Could not find AurigaDoc classes/JARs under aurigadoc.dir (expected bin/ or lib/**/*.jar): ${aurigaHome.absolutePath}"
            )
        }

        val srcDir = docSrcDir.get().asFile
        val dmFiles = srcDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("dm", ignoreCase = true) }
            .sortedBy { it.path }
            .toList()
        if (dmFiles.isEmpty()) {
            throw GradleException("No .dm manual source files found in ${srcDir.absolutePath}")
        }

        val javaExe = javaLauncher.get().executablePath.asFile.absolutePath
        val docmcJarFile = docmcJar.get().asFile
        val xmlTempDir = tempDir.get().asFile
        val outDir = docOutDir.get().asFile

        if (xmlTempDir.exists()) {
            xmlTempDir.deleteRecursively()
        }
        xmlTempDir.mkdirs()

        try {
            // Step 1: Convert .dm files to Auriga XML via docmc.jar
            dmFiles.forEach { dmFile ->
                val relPath = dmFile.relativeTo(srcDir).path.replace(File.separatorChar, '/')
                val xmlFile = File(xmlTempDir, relPath.removeSuffix(".dm") + ".xml")
                xmlFile.parentFile.mkdirs()
                execOps.exec {
                    workingDir = srcDir
                    executable = javaExe
                    args("-jar", docmcJarFile.absolutePath, dmFile.absolutePath, xmlFile.absolutePath)
                }
            }

            // Step 2: Copy CSS and PNG assets into output directory
            outDir.mkdirs()
            fsOps.copy {
                from(srcDir) {
                    include("**/*.css", "**/*.png")
                }
                into(outDir)
            }

            // Step 3: Run AurigaDoc Converter to generate multi-page HTML help
            val manualXml = File(xmlTempDir, "manual.xml")
            if (!manualXml.isFile) {
                throw GradleException("DocMC did not produce expected manual XML file: ${manualXml.absolutePath}")
            }
            val normalizedXmlPath = manualXml.absolutePath.replace(File.separatorChar, '/').trimStart('/')
            val manualXmlUrl = "file:///$normalizedXmlPath"

            execOps.javaexec {
                executable = javaExe
                classpath(aurigaClasspath)
                mainClass.set("com.aurigalogic.aurigadoc.cmdline.Converter")
                args(
                    "-mhtml",
                    "-XML",
                    manualXmlUrl,
                    "-OUT",
                    outDir.absolutePath
                )
            }

            // Step 4: Copy table_of_content.html to index.html
            val tocFile = File(outDir, "table_of_content.html")
            if (!tocFile.isFile) {
                throw GradleException("AurigaDoc completed without producing expected file: ${tocFile.absolutePath}")
            }
            tocFile.copyTo(File(outDir, "index.html"), overwrite = true)
        } finally {
            // Step 5: Clean temporary XML output
            xmlTempDir.deleteRecursively()
        }
    }
}

// Migrates Ant target: upload-doc
abstract class UploadDocTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val username: Property<String>

    @get:Internal
    abstract val password: Property<String>

    @get:Input
    abstract val remoteHost: Property<String>

    @get:Input
    abstract val remotePort: Property<Int>

    @get:Input
    abstract val remoteDir: Property<String>

    @get:Input
    abstract val trustHostKey: Property<Boolean>

    @TaskAction
    fun upload() {
        val user = username.orNull?.trim()
        if (user.isNullOrEmpty()) {
            throw GradleException(
                "Property 'sf.user' must be set (via -Psf.user=..., gradle.properties, or main/local.build.properties) to run '$name'."
            )
        }
        val pass = password.orNull?.trim()
        if (pass.isNullOrEmpty()) {
            throw GradleException(
                "Property 'sf.pass' must be set (via -Psf.pass=..., gradle.properties, or main/local.build.properties) to run '$name'."
            )
        }

        val localDir = sourceDir.get().asFile
        if (!localDir.isDirectory) {
            throw GradleException("Documentation directory does not exist: ${localDir.absolutePath}")
        }

        val host = remoteHost.get()
        val port = remotePort.get()
        val targetRemoteDir = remoteDir.get().trimEnd('/')

        val jsch = JSch()
        val session = jsch.getSession(user, host, port)
        session.setPassword(pass.toByteArray(Charsets.UTF_8))
        if (trustHostKey.get()) {
            session.setConfig("StrictHostKeyChecking", "no")
        }
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive,publickey")
        session.connect(30_000)
        try {
            val sftp = session.openChannel("sftp") as ChannelSftp
            sftp.connect(30_000)
            try {
                ensureRemoteDir(sftp, targetRemoteDir)
                var uploadedCount = 0
                localDir.walkTopDown()
                    .sortedBy { it.path }
                    .forEach { file ->
                        if (file == localDir) return@forEach
                        val relUnixPath = file.relativeTo(localDir).path.replace(File.separatorChar, '/')
                        val remotePath = "$targetRemoteDir/$relUnixPath"
                        if (file.isDirectory) {
                            ensureRemoteDir(sftp, remotePath)
                        } else if (file.isFile) {
                            sftp.put(file.absolutePath, remotePath, ChannelSftp.OVERWRITE)
                            uploadedCount++
                        }
                    }
                logger.lifecycle("Uploaded $uploadedCount documentation file(s) from ${localDir.absolutePath} to $user@$host:$targetRemoteDir")
            } finally {
                sftp.disconnect()
            }
        } finally {
            session.disconnect()
        }
    }

    private fun ensureRemoteDir(sftp: ChannelSftp, path: String) {
        if (path.isEmpty() || path == "/") return
        try {
            sftp.stat(path)
            return
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                throw e
            }
        }
        val isAbsolute = path.startsWith("/")
        val segments = path.split('/').filter { it.isNotEmpty() }
        var current = if (isAbsolute) "" else "."
        for (segment in segments) {
            current = if (current == ".") segment else "$current/$segment"
            try {
                sftp.stat(current)
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    sftp.mkdir(current)
                } else {
                    throw e
                }
            }
        }
    }
}

val configuredDocSrc: Provider<Directory> = envProperty("doc.src")
    .flatMap { path -> layout.dir(providers.provider { file(path) }) }
    .orElse(mainDir.dir("doc/manual"))

val configuredDocOut: Provider<Directory> = envProperty("doc.out")
    .flatMap { path -> layout.dir(providers.provider { file(path) }) }
    .orElse(docDir)

val dm2help = tasks.register<GenerateManualTask>("dm2help") {
    group = "documentation"
    description = "Compiles DocMC (.dm) manual sources to XML and generates HTML help via AurigaDoc"
    mustRunAfter(tasks.javadoc)
    docSrcDir.set(configuredDocSrc)
    gplFile.set(mainDir.file("gpl.txt"))
    docmcJar.set(mainDir.file("tools/docmc.jar"))
    docmcLibDir.set(mainDir.dir("tools/lib"))
    aurigadocDirPath.set(aurigadocDir)
    tempDir.set(docTempDir)
    docOutDir.set(configuredDocOut)
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
}

// Migrates Ant target: doc
val doc = tasks.register("doc") {
    group = "documentation"
    description = "Generates the TimeCult HTML manual documentation into build/doc"
    dependsOn(dm2help)
}

// Migrates Ant target: upload-doc
val uploadDoc = tasks.register<UploadDocTask>("uploadDoc") {
    group = "documentation"
    description = "Uploads generated documentation from build/doc to SourceForge via SFTP"
    dependsOn(doc)
    mustRunAfter(tasks.javadoc)
    sourceDir.set(configuredDocOut)
    username.set(sfUser)
    password.set(sfPass)
    remoteHost.set(envProperty("sf.host").orElse("web.sourceforge.net"))
    remotePort.set(envProperty("sf.port").map { it.toInt() }.orElse(22))
    remoteDir.set(envProperty("sf.doc.dir").orElse("/home/groups/t/ti/timecult/htdocs/help"))
    trustHostKey.set(true)
    outputs.upToDateWhen { false }
}

// Migrates Ant target: all
val all = tasks.register("all") {
    group = "build"
    description = "Builds OS-specific distribution, source package, and Windows installer (on Windows)"
    dependsOn(dist, sourcePackage)
    if (isOsWindows) {
        dependsOn(winsetup)
    }
}

// Migrates Ant target: clean
tasks.clean {
    delete(
        fileTree(layout.projectDirectory) {
            include("*.zip", "*.log", "*.exe")
        },
        fileTree(mainDir) {
            include("*.zip", "*.log", "*.exe")
        },
        winTempDir.file("version.iss"),
        winDistDir.file("$appName.exe")
    )
}
