import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import org.gradle.api.provider.ListProperty

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.baselineProfile)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room3)
    id("mishka.build-logic")
}

dependencies {
    baselineProfile(projects.baselineprofile)
    ksp(libs.androidx.room3.compiler)
    ksp(libs.androidx.appfunctions.compiler)
    implementation(platform(libs.koin.bom))
    implementation(libs.bundles.koin)
    implementation(libs.bundles.androidx.lifecycle)
    implementation(libs.androidx.navigationevent)
    implementation(libs.bundles.room)
    implementation(libs.bundles.kotlinx)
    implementation(libs.bundles.ktor)
    implementation(libs.bundles.miuix)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appfunctions)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.hiddenapibypass)
    implementation(libs.quickie.bundled)
    implementation(libs.scripta.editor)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(kotlin("test-junit"))
}

room3 {
    schemaDirectory("$projectDir/schemas")
}
val allAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
// 4 个 ABI 的 Go+cgo 交叉编译是构建时间主体，CI 用 -Pmishka.abis=arm64-v8a 只出目标包
// 本 fork 只发 arm64-v8a（自用机器全是 arm64，四 ABI 会把 CI runner 磁盘撑爆）。
// 需要兼容包时显式传 -Pmishka.abis=arm64-v8a,armeabi-v7a
val supportedAbis = providers.gradleProperty("mishka.abis")
    .orElse("arm64-v8a")
    .get()
    .split(",")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .also { requested ->
        require(requested.isNotEmpty() && allAbis.containsAll(requested)) {
            "mishka.abis 只接受 ${allAbis.joinToString()}"
        }
    }
val gitVersionCode = getGitVersionCode()

val properties = Properties()
runCatching { project.rootProject.file("local.properties").inputStream().use { properties.load(it) } }
val keystorePath: String? = (properties.getProperty("KEYSTORE_PATH") ?: System.getenv("KEYSTORE_PATH"))?.takeIf { it.isNotBlank() }
val keystorePwd: String? = properties.getProperty("KEYSTORE_PASS") ?: System.getenv("KEYSTORE_PASS")
val alias: String? = properties.getProperty("KEY_ALIAS") ?: System.getenv("KEY_ALIAS")
val pwd: String? = properties.getProperty("KEY_PASSWORD") ?: System.getenv("KEY_PASSWORD")
val keystoreFile = keystorePath?.let { path ->
    file(path).takeIf { it.exists() } ?: project.rootProject.file(path).takeIf { it.exists() }
}

@Suppress("UnstableApiUsage")
android {
    if (keystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = keystoreFile
                storePassword = keystorePwd
                keyAlias = alias
                keyPassword = pwd
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        release {
            optimization.enable = true
            vcsInfo.include = false
            proguardFiles("proguard-rules.pro")
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("release")
            applicationIdSuffix = ".debug"
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileSdk {
        version = release(ProjectConfig.Android.COMPILE_SDK) {
            minorApiLevel = ProjectConfig.Android.COMPILE_SDK_MINOR
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    defaultConfig {
        buildConfigField("String", "MIHOMO_VERSION", "\"${providers.gradleProperty("mihomo.version").orElse("dev").get()}\"")
        applicationId = ProjectConfig.PACKAGE_NAME
        minSdk = ProjectConfig.Android.MIN_SDK
        targetSdk = ProjectConfig.Android.TARGET_SDK
        versionName = ProjectConfig.VERSION_NAME
        versionCode = gitVersionCode
        // 只保留实际用到的语言（en/简/繁），库自带的其余翻译一并裁掉
        androidResources.localeFilters += listOf("en", "zh-rCN", "zh-rTW")
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    namespace = ProjectConfig.PACKAGE_NAME
    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += "lib/*/libandroidx.graphics.path.so"
        }
    }
    splits {
        abi {
            isEnable = true
            isUniversalApk = false
            reset()
            include(*supportedAbis.toTypedArray())
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        rootProject.layout.projectDirectory.file("app/compose_compiler_config.conf")
    )
}

baselineProfile {
    automaticGenerationDuringBuild = false
}

androidComponents {
    finalizeDsl { ext ->
        // AGP 9: 关闭 nonMinifiedRelease 继承自 release 的 optimization.enable
        ext.buildTypes.findByName("nonMinifiedRelease")?.optimization?.enable = false
        if (keystoreFile == null) {
            val debugSigning = ext.signingConfigs.getByName("debug")
            listOf("nonMinifiedRelease", "benchmarkRelease").forEach { name ->
                ext.buildTypes.findByName(name)?.signingConfig = debugSigning
            }
        }
    }
}

abstract class DownloadGeoFilesTask : DefaultTask() {
    @get:Input
    abstract val sources: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** 精简构建时要清掉的整包数据（以前下过、这次不打进包的） */
    @get:Input
    abstract val staleFiles: ListProperty<String>

    @TaskAction
    fun download() {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        staleFiles.get().forEach { name ->
            val stale = File(dir, name)
            if (stale.exists() && stale.delete()) logger.lifecycle("removed stale $name")
        }
        sources.get().forEach { (downloadUrl, fileName) ->
            val target = File(dir, fileName)
            val partial = File(dir, "$fileName.part")
            val connection = (URI(downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
            }
            try {
                val status = connection.responseCode
                check(status == HttpURLConnection.HTTP_OK) { "$downloadUrl responded HTTP $status" }
                connection.inputStream.use {
                    Files.copy(it, partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                connection.disconnect()
            }
            // 校验文件体积下限，防止 404/限流 HTML 伪装成数据文件落盘
            val size = partial.length()
            if (size < MIN_FILE_BYTES) {
                partial.delete()
                error("$fileName is only $size bytes, expected a data file (bad URL or rate limited?)")
            }
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            logger.lifecycle("$fileName downloaded to $target ($size bytes)")
        }
    }

    private companion object {
        const val HTTP_TIMEOUT_MS = 30_000
        const val MIN_FILE_BYTES = 512 * 1024L
    }
}

val downloadGeoFiles = tasks.register<DownloadGeoFilesTask>("downloadGeoFiles") {
    description = "Download the prebuilt Geo data and rule bundle into the assets source set"
    // 只打「规则真正会用到」的两份库：GEOIP/GEOSITE 规则依赖 geoip.metadb + geosite.dat。
    // ASN.mmdb 只有 asn 规则用、BundleMRS.7z 只有 .mrs 规则源用，二者合计 14.5MB，
    // 本 fork 的配置不用它们，默认不打进包；需要时传 -Pmishka.fullGeo=true。
    val fullGeo = providers.gradleProperty("mishka.fullGeo").orElse("false").get().toBoolean()
    val geoSources = buildMap {
        put("https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geoip.metadb", "geoip.metadb")
        put("https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.dat", "geosite.dat")
        if (fullGeo) {
            put("https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/GeoLite2-ASN.mmdb", "ASN.mmdb")
            put("https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/BundleMRS.7z", "BundleMRS.7z")
        }
    }
    sources.set(geoSources)
    staleFiles.set(if (fullGeo) emptyList() else listOf("ASN.mmdb", "BundleMRS.7z"))
    outputDir.set(layout.projectDirectory.dir("src/main/assets"))
    // 上游 latest tag 原地更新时 URL 不变，强制每次显式调用均重新拉取
    outputs.upToDateWhen { false }
}

// 避免 outputDir 与 mergeAssets 输入重叠导致未声明任务依赖冲突
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    mustRunAfter(downloadGeoFiles)
}

val mihomoSubmoduleDir = rootProject.layout.projectDirectory.dir("mihomo")
val mishkaCoreSourceDir = rootProject.layout.projectDirectory.dir("app/src/main/native/mishka_core")
val mihomoBuildTags = listOf("cmfa", "with_gvisor")
val mihomoVersion = providers.gradleProperty("mihomo.version").orElse("dev").get()
val mihomoVersionPath = "github.com/metacubex/mihomo/constant.Version"
val ndkDirectoryProvider = androidComponents.sdkComponents.ndkDirectory

val buildMihomoTasks = supportedAbis.map { abi ->
    val suffix = abi.replace("-", "_")
    tasks.register<GoBuildTask>("buildMihomo_$suffix") {
        group = "mihomo"
        description = "Build unified mihomo + JNI c-shared library (libmihomo.so) for $abi"
        goSourceDir.set(mishkaCoreSourceDir)
        // 追踪 replace 指向的 submodule 源码；反向过滤以覆盖 go:embed 内嵌资源
        replacedModuleSources.from(
            mihomoSubmoduleDir.asFileTree.matching {
                exclude(".git", ".github/**", "docs/**", "test/**", "**/*_test.go")
            }
        )
        this.abi.set(abi)
        versionName.set(mihomoVersion)
        buildTags.set(mihomoBuildTags)
        cgoEnabled.set(true)
        buildMode.set(GoBuildTask.BuildMode.CShared)
        ndkDirectory.set(ndkDirectoryProvider)
        minSdk.set(ProjectConfig.Android.MIN_SDK)
        moduleVersionPath.set(mihomoVersionPath)
        outputFile.set(layout.projectDirectory.file("src/main/jniLibs/$abi/libmihomo.so"))
        headerFile.set(layout.projectDirectory.file("src/main/jniLibs/$abi/libmihomo.h"))
    }
}

val buildMihomo = tasks.register("buildMihomo") {
    group = "mihomo"
    description = "Build unified mihomo library for all supported ABIs"
    dependsOn(buildMihomoTasks)
}

tasks.named("preBuild") {
    dependsOn(buildMihomo)
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(buildMihomo)
    }
}

abstract class CopyAppFunctionAssetsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val kspAssetsDir: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copyAssets() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        kspAssetsDir.asFileTree.forEach { file ->
            if (file.isFile) {
                file.copyTo(File(out, file.name), overwrite = true)
            }
        }
    }
}

androidComponents {
    // 剥除 release 冗余打包资源（不影响 services/**）；AppFunctions KSP 将 XML 产在 Java
    // resources/assets 下，会被 excludes("**") 一并剥掉，故单独转入 release assets。
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.resources.excludes.add("**")
        val capName = variant.name.replaceFirstChar(Char::uppercase)
        val copyTask = tasks.register<CopyAppFunctionAssetsTask>("copy${capName}AppFunctionAssets") {
            dependsOn("ksp${capName}Kotlin")
            kspAssetsDir.from(layout.buildDirectory.dir("generated/ksp/${variant.name}/resources/assets"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copyTask, CopyAppFunctionAssetsTask::outputDir)
    }
}

base {
    archivesName.set(
        "${ProjectConfig.APP_NAME}-v${ProjectConfig.VERSION_NAME}($gitVersionCode)",
    )
}
