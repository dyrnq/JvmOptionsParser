#!/usr/bin/env bash
#
# e2e test for JvmOptionsParser.
#
# usage: test/e2e.sh <jar> [expected-java-major]
#
# expected-java-major is the major version of the JDK that is supposed to be
# running this script. CI passes it in explicitly rather than letting the
# script guess it, because what is really under test here is how
# JvmOptionsParser derives the major version from `java.version` -- and that
# string is formatted differently by different distributions. Deriving the
# expectation from `java -version` would hide exactly the bug we want to
# catch.
#
set -euo pipefail

jar="${1:?usage: e2e.sh <jar> [expected-java-major]}"
expected_major="${2:-}"

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fixtures="$here/fixtures"

# The parser folds these into its output, so keep them out of the way unless
# a case deliberately sets them.
unset ES_JAVA_OPTS JAVA_OPTS JVM_OPTS JAVA_OPTIONS JVM_OPTIONS || true

conf="$(mktemp -d)"
trap 'rm -rf "$conf"' EXIT
export ES_PATH_CONF="$conf"

failures=0
pass() { printf '  ok    %s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*"; failures=$((failures + 1)); }

# The major version as the JVM reports it, parsed the same way the parser does.
detect_major() {
    local v
    v="$(java -version 2>&1 | head -n1 | sed -E 's/.*"([^"]+)".*/\1/')"
    case "$v" in
        1.*) printf '%s\n' "${v#1.}" | cut -d. -f1 ;;
        *)   printf '%s\n' "$v" | cut -d. -f1 ;;
    esac
}

# The fixture carries one marker per version range; this maps a major version
# to the marker the parser is expected to have selected.
branch_for() {
    case "$1" in
        8)                 printf '%s' '-Dfixture.branch=8' ;;
        9|10|11)           printf '%s' '-Dfixture.branch=11' ;;
        12|13|14|15|16|17) printf '%s' '-Dfixture.branch=17' ;;
        18|19|20|21)       printf '%s' '-Dfixture.branch=21' ;;
        22|23|24|25)       printf '%s' '-Dfixture.branch=25' ;;
        26)                printf '%s' '-Dfixture.branch=26' ;;
        27|28|29|30|31|32) printf '%s' '-Dfixture.branch=27' ;;
        *)                 printf '%s' '' ;;
    esac
}

printf 'e2e: %s (java %s)\n' "$jar" "$(java -version 2>&1 | head -n1)"

reported_major="$(detect_major)"
if [[ -n "$expected_major" && "$reported_major" != "$expected_major" ]]; then
    fail "java -version reports major $reported_major, expected $expected_major"
fi

expected_branch="$(branch_for "$expected_major")"
if [[ -z "$expected_branch" ]]; then
    fail "no expectation defined for major version '$expected_major'"
    exit 1
fi

expected_out="-Xms1g -Xmx1g $expected_branch -Dfixture.path=$conf -Dfixture.d=10-a -Dfixture.d=20-b"

# --- 1. directory mode -------------------------------------------------------
# <dir>/jvm.options plus <dir>/jvm.options.d/*.options, in sorted order.
actual="$(java -jar "$jar" "$fixtures")"
if [[ "$actual" == "$expected_out" ]]; then
    pass "directory mode"
else
    fail "directory mode"
    printf '        expected: %s\n' "$expected_out"
    printf '        actual:   %s\n' "$actual"
fi

# --- 2. file mode -----------------------------------------------------------
# <file> plus <file's parent>/jvm.options.d/*.options.
actual="$(java -jar "$jar" "$fixtures/jvm.options")"
if [[ "$actual" == "$expected_out" ]]; then
    pass "file mode"
else
    fail "file mode"
    printf '        expected: %s\n' "$expected_out"
    printf '        actual:   %s\n' "$actual"
fi

# --- 3. environment variables are appended ----------------------------------
# In the order of ENV_NAMES: ES_JAVA_OPTS, JAVA_OPTS, JVM_OPTS, JAVA_OPTIONS,
# JVM_OPTIONS.
actual="$(ES_JAVA_OPTS='-Xmx4g -Denv=es' \
         JAVA_OPTS='-Denv=java' \
         JVM_OPTS='-Denv=jvm' \
         JAVA_OPTIONS='-Denv=javaoptions' \
         JVM_OPTIONS='-Denv=jvmoptions' \
         java -jar "$jar" "$fixtures")"
expected_env="$expected_out -Xmx4g -Denv=es -Denv=java -Denv=jvm -Denv=javaoptions -Denv=jvmoptions"
if [[ "$actual" == "$expected_env" ]]; then
    pass "environment variables"
else
    fail "environment variables"
    printf '        expected: %s\n' "$expected_env"
    printf '        actual:   %s\n' "$actual"
fi

# --- 4. a malformed line is an error ----------------------------------------
bad="$conf/bad.options"
cat >"$bad" <<'EOF'
-Xms1g
this line is not a JVM option
13-8:-Dfixture.broken=1
EOF
set +e
out="$(java -jar "$jar" "$bad" 2>"$conf/stderr")"
rc=$?
err="$(cat "$conf/stderr")"
set -e
if [[ "$rc" -eq 1 ]]; then
    pass "malformed input exits 1"
else
    fail "malformed input exits $rc, expected 1"
fi
if [[ "$out" == "" ]]; then
    pass "malformed input writes nothing to stdout"
else
    fail "malformed input wrote to stdout: $out"
fi
if [[ "$err" == *"encountered [2] errors parsing"* ]]; then
    pass "malformed input reports 2 errors"
else
    fail "malformed input did not report 2 errors: $err"
fi

# --- 5. source launch (JDK 11+) ---------------------------------------------
# Gated on the JDK that is actually running, not on the expected one: the
# source launcher only exists from JDK 11 on, and on an older JDK the JVM
# would read the file name as a class name.
if [[ "$reported_major" -ge 11 ]]; then
    set +e
    actual="$(java "$here/../src/main/java/JvmOptionsParser.java" "$fixtures" 2>"$conf/stderr")"
    rc=$?
    set -e
    if [[ "$rc" -ne 0 ]]; then
        fail "source launch exited $rc: $(cat "$conf/stderr")"
    elif [[ "$actual" == "$expected_out" ]]; then
        pass "source launch"
    else
        fail "source launch"
        printf '        expected: %s\n' "$expected_out"
        printf '        actual:   %s\n' "$actual"
    fi
fi

if [[ "$failures" -gt 0 ]]; then
    printf 'e2e: %d check(s) failed\n' "$failures"
    exit 1
fi
printf 'e2e: all checks passed\n'
