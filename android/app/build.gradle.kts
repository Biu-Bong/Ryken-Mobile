import com.android.build.gradle.internal.api.BaseVariantOutputImpl

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}


/* 每次构建前把根目录网页同步进 assets/www（防止 www 旧拷贝导致 UI 版本不更新） */
tasks.register<Copy>("syncWeb") {
    from(files("../../index.html"))
    from(files("../../assets")) { into("assets") }
    into("src/main/assets/www")
}
tasks.named("preBuild") { dependsOn("syncWeb") }

/* ══════════════════════════════════════════════════════════════════
   版本模型（用户 2026-10-22）
     · 发行版本号 RELEASE_NAME —— 人工维护，只有真的发新版才改
     · 构建号 buildNo —— 每构建一次 +1，存 android/build-number.txt
   两者一起显示成 V1.1.1(168) debug / release。
   ⚠ 只在真构建（assemble/bundle/package/install）时递增：单纯 sync、tasks
     不涨号，否则 IDE 每同步一次编号就乱跳。
   ══════════════════════════════════════════════════════════════════ */
val RELEASE_NAME = "1.1.1"
val buildNoFile = rootProject.file("build-number.txt")
val isBuilding = gradle.startParameter.taskNames.any { t ->
    listOf("assemble", "bundle", "package", "install").any { k -> t.contains(k, ignoreCase = true) }
}
val buildNo: Int = ((buildNoFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()) ?: 110)
    .let { if (isBuilding) it + 1 else it }
if (isBuilding) {
    buildNoFile.writeText("$buildNo\n")
    logger.lifecycle("[version] 发行 $RELEASE_NAME · 构建号 $buildNo")
}

android {
    namespace = "cn.rkmetter.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "cn.rkmetter.mobile"
        minSdk = 24
        targetSdk = 34
        /* ── 版本模型（用户 2026-10-22 定）──
           versionName = **发行版本号**，人工维护（前面那个 1.1.0）
           versionCode = **构建号**，每构建一次 +1，存在 android/build-number.txt
           界面显示成 V1.1.1(168) debug / V1.1.1(168) release（后缀来自 buildType）
           「检查更新」按构建号比较 —— 版本名不变、只重新出包也能识别出新构建 */
        versionCode = buildNo
        versionName = RELEASE_NAME
    }

    // 产物命名：RK-Metter-<版本>-<构建号>-<类型>.APK（后缀一律大写，跨项目规则）
    applicationVariants.all {
        outputs.all {
            // 文件名带上构建号，同一发行版本多次出包不会互相覆盖
            (this as BaseVariantOutputImpl).outputFileName =
                "RK-Metter-${RELEASE_NAME}-${buildNo}-${buildType.name}.APK"
        }
    }

    buildTypes {
        debug {
            /* 后缀进 versionName：界面据此显示 debug / release（原生读到的就是带后缀的版本名） */
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            // 用 debug 签名，方便直接安装
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

// 不引 AndroidX，减少依赖下载。WebView 用系统框架的实现。
dependencies {
}
