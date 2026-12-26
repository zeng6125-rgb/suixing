plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val rustAbi = providers.gradleProperty("rustAbi").orNull
val splitAbis = providers.gradleProperty("splitAbis").orNull?.toBooleanStrictOrNull() == true && rustAbi == null

android {
    namespace = "com.suixing.agent"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.suixing.agent"
        minSdk = 26
        targetSdk = 37
        rustAbi?.let { ndk.abiFilters.add(it) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 751
        versionName = "0.9.23"
        resourceConfigurations += listOf("zh", "en")
    }

    if (splitAbis) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
                isUniversalApk = true
            }
        }
    }

    signingConfigs {
        create("sideload") {
            storeFile = file("sideload.keystore")
            // 别名/密码是更名前的旧名，**不能改**：app/sideload.keystore 就是用这个名字生成的，
            // 改了等于换签名 ⇒ 已安装的版本无法覆盖安装。
            storePassword = "lingshu"
            keyAlias = "lingshu"
            keyPassword = "lingshu"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // **开 R8**（issue #57 P1-a）。`material-icons-extended` 已从依赖去掉
            // （36MB / 11,105 个 class 不再进 dex），但库代码与未使用的资源仍需收缩；
            // `proguard-rules.pro` 里备着 `@Serializable` 的 -if 全套与 Shizuku 的 keep。
            // 真机冒烟（流式聊天 / 工具调用 / MCP / 插件 / 语音 / 无障碍）仍是出货前必做，
            // 单测跑的是未混淆类，拦不住运行期反射问题。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // A stable self-signed key is committed for sideload builds so that
            // successive CI artifacts can be installed over each other.
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // **Kotlin 2.4 起 `kotlinOptions` 已被移除**（报 "Using 'jvmTarget: String' is an error"），
    // 迁移到 compilerOptions DSL（现已升级至 Compose BOM 2026.12.01 + Kotlin 2.5.20-Beta1）。
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // **Compose 编译器度量**（性能审计用）：产出模块报告与类报告，逐个 Composable
            // 标明 skippable/restartable。是判断「有没有实际优化」的唯一硬指标 —— 只写文件，
            // 不影响产物行为。报告位置：app/build/compose-reports/。
            freeCompilerArgs.addAll(
                "-P",
                "plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=" +
                    layout.buildDirectory.get().asFile.path + "/compose-reports",
                "-P",
                "plugin:androidx.compose.compiler.plugins.kotlin:metricsDestination=" +
                    layout.buildDirectory.get().asFile.path + "/compose-metrics",
            )
        }
    }

    buildFeatures {
        compose = true
    }

    // PTY keeps its existing C++ library; read-only file search links a locked Rust staticlib.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Bash 使用四 ABI 的 Android/Bionic 构建及共享依赖，BusyBox 保留 Debian ARM64 静态包。
        // 可执行文件均以 jniLibs/<ABI>/lib*.so 随包分发。**必须 legacy packaging**：
        // AGP 默认把 .so 留在 APK 里靠 mmap 加载，那样没有可执行文件路径，execve 起不来。
        // 解压后它们落在 nativeLibraryDir —— 那是 Android 10+ 唯一允许 app 执行自己文件的目录
        // （filesDir 因 W^X 被禁）。
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    testBuildType = "release"
}

dependencies {
    // #61: device-only PTY tests; CI without an emulator still compiles the app.
    androidTestImplementation("androidx.test.ext:junit:1.4.0-alpha04")
    androidTestImplementation("androidx.test:runner:1.8.0-alpha04")
    androidTestCompileOnly("com.google.errorprone:error_prone_annotations:2.54.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-compose:1.14.0-alpha03")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.12.0-rc01")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.12.0-rc01")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.12.0-rc01")
    implementation("androidx.lifecycle:lifecycle-process:2.12.0-rc01")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.datastore:datastore-preferences:1.4.0-alpha01")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.webkit:webkit:1.19.0-alpha04")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    implementation(platform("androidx.compose:compose-bom-alpha:2026.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    val miuixVersion = "0.9.5-rc06"
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:$miuixVersion")
    // 不再需要 material-icons-extended（issue #57 P1-b）：全仓只用到 5 个图标，
    // 已全部换成本仓 `res/drawable/ic_*.xml` 的 Lucide 图形（ic_rotate_cw / ic_eye /
    // ic_eye_off / ic_circle_check / ic_circle）。那个 AAR 的 classes.jar 是 36MB / 11,105 个
    // class，不开 R8 时会整体进 dex。

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.tukaani:xz:1.13")
    implementation("com.github.mwiede:jsch:2.28.10")

    // **图片加载换 Coil 3**（issue #44 第 10 项）：替代手写的 BitmapFactory 降采样 +
    // 容量 4 的 LRU。Coil 提供内存/磁盘双缓存、按目标尺寸自动采样、生命周期感知，
    // 且解码在自己 Dispatcher 上（组合期零阻塞）。助手正文的 HTTP(S) 图片由 OkHttp 取回。
    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.12.0-rc01")
    // MockK stands in for the Android-bound collaborators (CapabilityHub hooks Shizuku in
    // its init, SkillStore/MemoryStore want a Context) without ever running their
    // constructors, which is what makes engine-level tests possible on the JVM.
    testImplementation("io.mockk:mockk:1.14.13")
}



































































/**
 * Release 变体也跑单测。
 *
 * 为什么要有这一块：用户明确禁止 Debug 任务（见 WORK_MEMORY §8.135），而 AGP 默认只为 Debug
 * 建单元测试任务，于是「改了代码却没有任何可执行的测试」——R4 这类回归恰好就是这么漏掉的。
 * 这里只**新增测试任务**，不参与打包：`assembleRelease` 的产物与输入都因此不变。
 */
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        (variant as? com.android.build.api.variant.HasUnitTestBuilder)?.enableUnitTest = true
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_stability.conf"))
}
