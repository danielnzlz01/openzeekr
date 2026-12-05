#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive

# 1. Persist Android SDK environment variables in ~/.bashrc for non-interactive shells
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
if [ -f "${HOME}/.bashrc" ]; then
  sed -i '/case \$- in/,/esac/d' "${HOME}/.bashrc" 2>/dev/null || true
fi
touch "${HOME}/.bashrc"
grep -qxF "export ANDROID_HOME=${SDK_ROOT}" "${HOME}/.bashrc" || echo "export ANDROID_HOME=${SDK_ROOT}" >> "${HOME}/.bashrc"
grep -qxF "export ANDROID_SDK_ROOT=${SDK_ROOT}" "${HOME}/.bashrc" || echo "export ANDROID_SDK_ROOT=${SDK_ROOT}" >> "${HOME}/.bashrc"
export ANDROID_HOME="${SDK_ROOT}"
export ANDROID_SDK_ROOT="${SDK_ROOT}"

# 2. Install required Android SDK packages (pinned NDK read dynamically from gradle.properties)
SDKMANAGER="$(command -v sdkmanager 2>/dev/null || find "${SDK_ROOT}/cmdline-tools" -name sdkmanager -type f 2>/dev/null | sort -V | tail -n 1 || true)"
if [ -z "${SDKMANAGER}" ]; then
  echo "ERROR: sdkmanager not found under PATH or ${SDK_ROOT}/cmdline-tools" >&2
  exit 1
fi

NDK_VER="$(grep '^openzeekr.ndkVersion=' gradle.properties | cut -d= -f2 | tr -d '\r')"
CMAKE_VER="3.22.1"
COMPILE_SDK="$(grep -E '^[[:space:]]*compileSdk[[:space:]]*=' app/build.gradle.kts | head -n 1 | grep -oE '[0-9]+' || echo 35)"

MISSING_PKGS=()
[ -d "${SDK_ROOT}/platforms/android-${COMPILE_SDK}" ] || MISSING_PKGS+=("platforms;android-${COMPILE_SDK}")
[ -d "${SDK_ROOT}/build-tools/${COMPILE_SDK}.0.0" ] || MISSING_PKGS+=("build-tools;${COMPILE_SDK}.0.0")
[ -n "${NDK_VER}" ] && [ ! -d "${SDK_ROOT}/ndk/${NDK_VER}" ] && MISSING_PKGS+=("ndk;${NDK_VER}")
[ -d "${SDK_ROOT}/cmake/${CMAKE_VER}" ] || MISSING_PKGS+=("cmake;${CMAKE_VER}")

if [ "${#MISSING_PKGS[@]}" -gt 0 ]; then
  echo "Installing missing Android SDK packages: ${MISSING_PKGS[*]}"
  yes | "${SDKMANAGER}" --sdk_root="${SDK_ROOT}" --licenses >/dev/null 2>&1 || true
  "${SDKMANAGER}" --sdk_root="${SDK_ROOT}" --install "${MISSING_PKGS[@]}"
else
  echo "Android SDK packages already installed (android-${COMPILE_SDK}, build-tools ${COMPILE_SDK}.0.0, ndk ${NDK_VER}, cmake ${CMAKE_VER})."
fi

# 3. Route Gradle Maven Central & Robolectric runtime downloads via Google's Maven Central mirror
#    to avoid HTTP 429 rate-limiting on cloud VMs without modifying any tracked repository files.
mkdir -p "${HOME}/.gradle/init.d"
cat > "${HOME}/.gradle/init.d/maven-central-mirror.gradle" <<'EOF'
def mirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2"

def rewriteRepos = { repos ->
    repos.all { repo ->
        if (repo instanceof org.gradle.api.artifacts.repositories.MavenArtifactRepository) {
            def url = repo.url?.toString() ?: ""
            if (url.startsWith("https://repo.maven.apache.org/maven2") ||
                url.startsWith("https://repo1.maven.org/maven2")) {
                repo.setUrl(mirrorUrl)
            }
        }
    }
}

gradle.settingsEvaluated { settings ->
    rewriteRepos(settings.pluginManagement.repositories)
    rewriteRepos(settings.dependencyResolutionManagement.repositories)
}

gradle.projectsEvaluated {
    rootProject.allprojects { proj ->
        proj.tasks.withType(org.gradle.api.tasks.testing.Test).configureEach { t ->
            if (!t.systemProperties.containsKey("robolectric.dependency.repo.url")) {
                t.systemProperty("robolectric.dependency.repo.url", mirrorUrl)
            }
        }
    }
}
EOF

# 4. Configure upstream git remote with --no-tags so local 4-part fork tags stay isolated
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  git remote get-url upstream >/dev/null 2>&1 || git remote add upstream https://github.com/borconi/openzeekr.git
  git config remote.upstream.tagOpt --no-tags
fi

# 5. Ensure gradlew is executable
[ -f "./gradlew" ] && chmod +x ./gradlew

echo "openzeekr environment setup complete."
