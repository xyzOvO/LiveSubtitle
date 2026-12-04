plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wo.livesub"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wo.livesub"
        // AudioPlaybackCaptureConfiguration 自 Android Q(API 29) 起可用。
        minSdk = 29
        // 故意压在 34：避免 Android 15 (API 35) 对「后台启动 FGS 前必须已有可见 overlay」的新限制。
        // 这不等同于绕过合规要求，只是减少第一版的平台差异；后续适配 API 35 再调整。
        targetSdk = 34
        // versionCode 必须随每次装机变化：MIUI 桌面按 versionCode 缓存图标，
        // 版本号不变时换了图标也不会刷新（换图标后仍显示旧图的直接原因）。
        versionCode = 120
        versionName = "1.2.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // L1.5 语言分包：默认 all（全语种，<2G，离线 MT 全可用）。
    // 单独出包用 -PlivesubLang=en / ja / zh，只打该语种 ASR + 对应 MT + 标点。
    // 这是构建期切分，不影响运行时行为；离线档仍按 ApiConfig.enabled=false 零联网。
    val buildLang = (project.findProperty("livesubLang") as String? ?: "all").lowercase()
    if (buildLang !in setOf("all", "en", "ja", "zh")) {
        throw GradleException("livesubLang must be one of: all, en, ja, zh (got: $buildLang)")
    }

    sourceSets {
        getByName("main") {
            // 模型文件由 tools/prepare_models.py 放入 assets；运行时只从本地 assets 读取。
            assets.srcDirs("src/main/assets")
        }
    }

    // L1.5 分包：两种机制叠加，确保 aapt2 打包阶段真正剔除（SourceDirectorySet.exclude
    // 在 AGP 8.5.2 下对 assets 目录不生效，实测 en 包仍带全部 1115MB 资产）。
    val langExcludes = if (buildLang != "all") {
        val asrDirs = mapOf(
            "en" to listOf("sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01",
                "sherpa-onnx-paraformer-zh-2024-03-09"),
            "ja" to listOf("sherpa-onnx-whisper-base.en",
                "sherpa-onnx-paraformer-zh-2024-03-09"),
            "zh" to listOf("sherpa-onnx-whisper-base.en",
                "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01"),
        )
        asrDirs.getValue(buildLang).map { "asr/$it/**" } +
            listOf("en", "ja").filter { it != buildLang }.map { "mt/$it/**" }
    } else emptyList()
    if (langExcludes.isNotEmpty()) {
        val mainAssets = android.sourceSets.getByName("main").assets
        langExcludes.forEach { mainAssets.exclude(it) }
    }

    androidResources {
        noCompress("onnx", "tsv", "txt", "json", "md")
    }

    // 实测：SourceDirectorySet.exclude 与 ignoreAssetsPattern 在 AGP 8.5.2 下都未能从
    // mergeAssets 产物/APK 中剔除目录（en 包仍为 1115MB）。兜底方案：mergeAssets 结束后
    // 直接从合并产物里物理删除被裁模型目录，后续 compress/package 只读合并产物。
    if (langExcludes.isNotEmpty()) {
        tasks.matching { it.name == "mergeDebugAssets" || it.name == "mergeReleaseAssets" }
            .configureEach {
                doLast {
                    val variant = if (name.contains("Debug")) "debug" else "release"
                    val merged = layout.buildDirectory.dir("intermediates/assets/$variant/$name").get().asFile
                    langExcludes.forEach { pattern ->
                        val rel = pattern.removeSuffix("/**")
                        val dir = File(merged, rel)
                        if (dir.exists()) {
                            val before = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                            if (dir.deleteRecursively()) {
                                println("[livesubLang=$buildLang] removed assets/$rel (${before / 1048576} MB)")
                            }
                        }
                    }
                }
            }
    }

    packaging {
        jniLibs {
            // 静态链接 sherpa AAR 的 arm64-v8a 不带 libonnxruntime.so，但其它 ABI 仍带；
            // ORT AAR 也带同名库，mergeDebugNativeLibs 会先撞 duplicate，故对同名库取第一份。
            pickFirsts += "**/libonnxruntime.so"
            // 静态链接 sherpa AAR 与 onnxruntime-android 只保留 arm64-v8a；
            // 若两者都带 libc++_shared.so，取第一份避免 duplicate .so。
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE", "META-INF/NOTICE.txt")
        }
    }
}

dependencies {
    // sherpa-onnx v1.12.33 官方 release AAR；tools/install_sherpa_aar.py 校验 SHA-256 后放入 local-maven。
    implementation("com.k2fsa.sherpa.onnx:sherpa-onnx:1.12.33")
    // 离线 MT：仅使用 ONNX Runtime Java API，不引入任何网络翻译 SDK。
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.29.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
