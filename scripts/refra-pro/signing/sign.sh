#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set +x
set -euo pipefail
umask 077
ulimit -c 0
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS CLASSPATH
if [[ $# != 2 && $# != 3 || $# == 3 && $3 != --self-test ]]; then
    echo 'Usage: sign.sh INPUT.apk OUTPUT.apk [--self-test]' >&2
    exit 2
fi
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
jar=$sdk/build-tools/37.0.0/lib/apksigner.jar
[[ -r $jar ]] || { echo 'Android build-tools 37.0.0 are required' >&2; exit 2; }
options=()
if [[ ${3:-} == --self-test ]]; then
    unset REFRA_KEYSTORE_B64 REFRA_STORE_PASSWORD REFRA_KEY_ALIAS REFRA_KEY_PASSWORD REFRA_CERT_SHA256
    options+=(--add-exports=java.base/sun.security.tools.keytool=ALL-UNNAMED
              --add-exports=java.base/sun.security.x509=ALL-UNNAMED)
fi
# Source-file mode: no Gradle, project classpath, key files, helper processes or compilation output.
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx768m -XX:-HeapDumpOnOutOfMemoryError -XX:ErrorFile=/dev/null \
    "${options[@]}" -cp "$jar" "${BASH_SOURCE[0]%/*}/RefraSigner.java" "$@"
