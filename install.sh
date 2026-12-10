#!/usr/bin/env bash
set -euo pipefail

# Configuration Defaults
REPO="oscarbol09/jvm-mcp"
BIN_DIR="${HOME}/.local/bin"
EXECUTABLE_NAME="jvm-mcp"
INSTALL_DIR="${HOME}/.local/share/jvm-mcp"
VERSION="latest"
UNINSTALL=false

# Parse CLI Options
require_option_value() {
    if [ "$#" -lt 2 ]; then
        echo "Error: Missing value for $1. Use --help for usage." >&2
        exit 1
    fi
    case "$2" in
        ""|-*)
            echo "Error: Missing value for $1. Use --help for usage." >&2
            exit 1
            ;;
    esac
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version|-v)
            require_option_value "$@"
            VERSION="$2"
            shift 2
            ;;
        --uninstall|-u)
            UNINSTALL=true
            shift
            ;;
        --install-dir)
            require_option_value "$@"
            INSTALL_DIR="$2"
            shift 2
            ;;
        --bin-dir)
            require_option_value "$@"
            BIN_DIR="$2"
            shift 2
            ;;
        --help|-h)
            echo "JVM-MCP Universal Installer"
            echo "Usage: install.sh [options]"
            echo ""
            echo "Options:"
            echo "  --version, -v <version>  Install a specific release version (e.g. v1.1.0 or 1.1.0)"
            echo "  --uninstall, -u          Uninstall JVM-MCP from the system"
            echo "  --install-dir <dir>      Installation directory (default: ~/.local/share/jvm-mcp)"
            echo "  --bin-dir <dir>          Binary symlink directory (default: ~/.local/bin)"
            echo "  --help, -h               Show this help message"
            exit 0
            ;;
        *)
            echo "Error: Unknown argument '$1'. Use --help for usage." >&2
            exit 1
            ;;
    esac
done

# Validate installation directory before any destructive or filesystem operations
normalize_path() {
    local path="${1:-}"
    if command -v cygpath >/dev/null 2>&1; then
        case "$(uname -s 2>/dev/null || true)" in
            MINGW*|MSYS*|CYGWIN*)
                case "${path}" in
                    [A-Za-z]:*|\\*)
                        path="$(cygpath -u "${path}")"
                        ;;
                esac
                ;;
        esac
    fi

    while [[ "${path}" == */ && "${path}" != "/" ]]; do
        path="${path%/}"
    done

    if [ -z "${path}" ]; then
        return 1
    fi

    if [[ "${path}" != /* ]]; then
        path="${PWD%/}/${path}"
    fi

    local IFS='/'
    local -a parts=()
    local -a stack=()
    local part
    read -ra parts <<< "${path}"
    for part in "${parts[@]}"; do
        case "${part}" in
            ""|".")
                continue
                ;;
            "..")
                if [ "${#stack[@]}" -gt 1 ]; then
                    stack=("${stack[@]:0:$((${#stack[@]} - 1))}")
                elif [ "${#stack[@]}" -eq 1 ]; then
                    stack=()
                fi
                ;;
            *)
                stack+=("${part}")
                ;;
        esac
    done

    if [ "${#stack[@]}" -eq 0 ]; then
        printf '/\n'
        return 0
    fi

    local normalized=""
    for part in "${stack[@]}"; do
        normalized="${normalized}/${part}"
    done
    printf '%s\n' "${normalized}"
}

resolve_existing_path() {
    local target="$1"
    if [ -d "${target}" ]; then
        (cd -P -- "${target}" >/dev/null 2>&1 && pwd -P)
        return 0
    fi
    return 1
}

is_same_or_ancestor() {
    local candidate="$1"
    local protected="$2"
    if [ -z "${candidate}" ] || [ -z "${protected}" ]; then
        return 1
    fi
    if [ "${candidate}" = "/" ] || [ "${candidate}" = "${protected}" ]; then
        return 0
    fi
    case "${protected}" in
        "${candidate}/"*)
            return 0
            ;;
    esac
    return 1
}

validate_install_dir() {
    local raw_dir="${1:-}"
    local trimmed_whitespace="${raw_dir//[[:space:]]/}"
    if [ -z "${trimmed_whitespace}" ]; then
        echo "Error: Unsafe installation directory: path cannot be empty." >&2
        exit 1
    fi

    local trimmed_slashes="${raw_dir}"
    while [[ "${trimmed_slashes}" == */ && "${trimmed_slashes}" != "/" ]]; do
        trimmed_slashes="${trimmed_slashes%/}"
    done
    while [[ "${trimmed_slashes}" == *\\ && "${trimmed_slashes}" != "\\" ]]; do
        trimmed_slashes="${trimmed_slashes%\\}"
    done

    case "${trimmed_slashes}" in
        .|..)
            echo "Error: Unsafe installation directory '${raw_dir}'." >&2
            exit 1
            ;;
        [A-Za-z]:|\\\\*\\*)
            if [[ "${trimmed_slashes}" =~ ^[A-Za-z]:$ ]] || [[ "${trimmed_slashes}" =~ ^\\\\[^\\]+\\[^\\]+$ ]]; then
                echo "Error: Unsafe installation directory '${raw_dir}': filesystem root is prohibited." >&2
                exit 1
            fi
            ;;
    esac

    local normalized
    if ! normalized="$(normalize_path "${raw_dir}")"; then
        echo "Error: Unsafe installation directory '${raw_dir}'." >&2
        exit 1
    fi

    local resolved
    if ! resolved="$(resolve_existing_path "${normalized}")"; then
        resolved="${normalized}"
    fi

    local -a blocked_exact=(
        "/"
        "/home"
        "/Users"
        "/usr"
        "/usr/local"
        "/bin"
        "/sbin"
        "/etc"
        "/var"
        "/opt"
        "/tmp"
        "/root"
        "/Applications"
        "/System"
        "/Library"
    )

    local candidate blocked blocked_resolved
    for candidate in "${normalized}" "${resolved}"; do
        if [ "${candidate}" = "/" ]; then
            echo "Error: Unsafe installation directory '${raw_dir}': filesystem root is prohibited." >&2
            exit 1
        fi
        for blocked in "${blocked_exact[@]}"; do
            if [ "${candidate}" = "${blocked}" ]; then
                echo "Error: Unsafe installation directory '${raw_dir}': system directory '${blocked}' is prohibited." >&2
                exit 1
            fi
            if blocked_resolved="$(resolve_existing_path "${blocked}")" && [ "${candidate}" = "${blocked_resolved}" ]; then
                echo "Error: Unsafe installation directory '${raw_dir}': system directory '${blocked}' is prohibited." >&2
                exit 1
            fi
        done
    done

    if [ -n "${HOME:-}" ]; then
        local norm_home resolved_home
        if norm_home="$(normalize_path "${HOME}")"; then
            if ! resolved_home="$(resolve_existing_path "${norm_home}")"; then
                resolved_home="${norm_home}"
            fi
            if is_same_or_ancestor "${normalized}" "${norm_home}" ||
                is_same_or_ancestor "${resolved}" "${resolved_home}"; then
                echo "Error: Unsafe installation directory '${raw_dir}': cannot target HOME or its ancestor directories." >&2
                exit 1
            fi
        fi
    fi
}

validate_install_dir "${INSTALL_DIR}"

# Handle Uninstallation
if [ "$UNINSTALL" = true ]; then
    echo "Uninstalling JVM-MCP..."
    rm -f "${BIN_DIR}/${EXECUTABLE_NAME}"
    rm -rf "${INSTALL_DIR}"

    for rc in "${HOME}/.bashrc" "${HOME}/.zshrc" "${HOME}/.bash_profile" "${HOME}/.profile"; do
        [ -f "$rc" ] && [ ! -L "$rc" ] || continue
        grep -Fxq '# >>> jvm-mcp >>>' "$rc" || continue
        temp="$(mktemp "${rc}.jvm-mcp.XXXXXX")"
        cp -p "$rc" "$temp"
        if awk '
            /^# >>> jvm-mcp >>>$/ { if (inside) exit 1; inside = 1; next }
            /^# <<< jvm-mcp <<<$/{ if (!inside) exit 1; inside = 0; next }
            !inside { print }
            END { if (inside) exit 1 }
        ' "$rc" > "$temp"; then
            mv -f "$temp" "$rc"
            echo "Cleaned JVM-MCP PATH block from ${rc}"
        else
            rm -f "$temp"
            echo "Warning: unmatched JVM-MCP markers in ${rc}; left unchanged" >&2
            exit 1
        fi
    done
    echo "JVM-MCP has been completely uninstalled from ${INSTALL_DIR} and ${BIN_DIR}."
    exit 0
fi

# 1. Detect OS
OS="$(uname -s)"
case "${OS}" in
    Linux*)     OS_NAME="linux" ;;
    Darwin*)    OS_NAME="macos" ;;
    *)          echo "Error: Unsupported OS: ${OS}" >&2; exit 1 ;;
esac

# 2. Detect Architecture
ARCH="$(uname -m)"
case "${ARCH}" in
    x86_64|amd64)   ARCH_NAME="amd64" ;;
    arm64|aarch64)  ARCH_NAME="aarch64" ;;
    *)              echo "Error: Unsupported architecture: ${ARCH}" >&2; exit 1 ;;
esac

RELEASE_ASSET="jvm-mcp-${OS_NAME}-${ARCH_NAME}.tar.gz"

if [ "$VERSION" != "latest" ]; then
    [[ "$VERSION" != v* ]] && VERSION="v${VERSION}"
    DOWNLOAD_URL="https://github.com/${REPO}/releases/download/${VERSION}/${RELEASE_ASSET}"
    SHA_URL="https://github.com/${REPO}/releases/download/${VERSION}/${RELEASE_ASSET}.sha256"
    CHECKSUMS_URL="https://github.com/${REPO}/releases/download/${VERSION}/checksums.txt"
else
    DOWNLOAD_URL="https://github.com/${REPO}/releases/latest/download/${RELEASE_ASSET}"
    SHA_URL="https://github.com/${REPO}/releases/latest/download/${RELEASE_ASSET}.sha256"
    CHECKSUMS_URL="https://github.com/${REPO}/releases/latest/download/checksums.txt"
fi

# 3. Setup temporary workspace with trap cleanup
TMP_DIR="$(mktemp -d 2>/dev/null || mktemp -d -t 'jvm-mcp')"
BACKUP_DIR=""
restore_backup() {
    if [ -n "${BACKUP_DIR:-}" ] && [ -e "${BACKUP_DIR}" ]; then
        echo "Installation failed. Restoring previous installation..." >&2
        rm -rf "${INSTALL_DIR}" || true
        mv "${BACKUP_DIR}" "${INSTALL_DIR}" || true
        BACKUP_DIR=""
    fi
}
cleanup() {
    local exit_code=$?
    if [ "${exit_code}" -ne 0 ]; then
        restore_backup
    fi
    rm -rf "${TMP_DIR}"
}
trap cleanup EXIT INT TERM

# 4. Download Release Asset
echo "Downloading ${RELEASE_ASSET} from GitHub (${VERSION})..."
if ! curl -fsSL "${DOWNLOAD_URL}" -o "${TMP_DIR}/${RELEASE_ASSET}"; then
    echo "Error: Failed to download ${RELEASE_ASSET} from ${DOWNLOAD_URL}" >&2
    echo "Please verify that a release asset exists for ${OS_NAME}-${ARCH_NAME}." >&2
    echo "Check available releases at: https://github.com/${REPO}/releases" >&2
    exit 1
fi

# 5. Fetch and Verify SHA-256 Checksum
echo "Verifying SHA-256 checksum..."
SHA_FILE="${TMP_DIR}/${RELEASE_ASSET}.sha256"

if curl -fsSL "${SHA_URL}" -o "${SHA_FILE}" 2>/dev/null; then
    : # Successfully fetched asset-specific .sha256 file
elif curl -fsSL "${CHECKSUMS_URL}" -o "${TMP_DIR}/checksums.txt" 2>/dev/null; then
    awk -v asset="${RELEASE_ASSET}" '
        $2 == asset || $2 == "*" asset { print $1; found = 1; exit }
        END { if (!found) exit 1 }
    ' "${TMP_DIR}/checksums.txt" > "${SHA_FILE}" || {
        echo "Error: ${RELEASE_ASSET} entry not found in checksums.txt" >&2
        exit 1
    }
else
    echo "Error: Could not retrieve SHA-256 checksum file (${RELEASE_ASSET}.sha256 or checksums.txt)" >&2
    exit 1
fi

EXPECTED_HASH="$(awk '{print $1}' "${SHA_FILE}" | tr -d '\r\n ')"
if [[ ! "${EXPECTED_HASH}" =~ ^[0-9a-fA-F]{64}$ ]]; then
    echo "Error: Checksum file does not contain a valid 64-character SHA-256 hexadecimal hash: '${EXPECTED_HASH}'" >&2
    exit 1
fi

ACTUAL_HASH=""
if command -v sha256sum >/dev/null 2>&1; then
    ACTUAL_HASH="$(sha256sum "${TMP_DIR}/${RELEASE_ASSET}" | awk '{print $1}')"
elif command -v shasum >/dev/null 2>&1; then
    ACTUAL_HASH="$(shasum -a 256 "${TMP_DIR}/${RELEASE_ASSET}" | awk '{print $1}')"
elif command -v openssl >/dev/null 2>&1; then
    ACTUAL_HASH="$(openssl dgst -sha256 "${TMP_DIR}/${RELEASE_ASSET}" | awk '{print $NF}')"
else
    echo "Error: No SHA-256 verification tool available (sha256sum, shasum, or openssl required)." >&2
    exit 1
fi

EXPECTED_HASH="$(printf '%s' "${EXPECTED_HASH}" | tr '[:upper:]' '[:lower:]')"
ACTUAL_HASH="$(printf '%s' "${ACTUAL_HASH}" | tr -d '\r\n ' | tr '[:upper:]' '[:lower:]')"

if [ "${EXPECTED_HASH}" != "${ACTUAL_HASH}" ]; then
    echo "Error: SHA-256 verification failed!" >&2
    echo "  Expected: ${EXPECTED_HASH}" >&2
    echo "  Actual:   ${ACTUAL_HASH}" >&2
    exit 1
fi

echo "SHA-256 checksum verified successfully."

# 6. Extract into target directory with path traversal protection
# Validate the complete archive listing before changing an existing installation.
if ! tar -tzf "${TMP_DIR}/${RELEASE_ASSET}" > "${TMP_DIR}/archive-entries.txt"; then
    echo "Error: Could not list archive entries." >&2
    exit 1
fi
while IFS= read -r entry; do
    case "$entry" in
        /*|..|../*|*/../*|*/..)
            echo "Error: Unsafe archive path detected: ${entry}" >&2
            exit 1
            ;;
    esac
done < "${TMP_DIR}/archive-entries.txt"

echo "Extracting JVM-MCP to staging directory..."
STAGE_DIR="${TMP_DIR}/staged"
mkdir -p "${STAGE_DIR}"
tar -xzf "${TMP_DIR}/${RELEASE_ASSET}" -C "${STAGE_DIR}"

STAGED_EXE=""
if [ -f "${STAGE_DIR}/${EXECUTABLE_NAME}" ]; then
    chmod +x "${STAGE_DIR}/${EXECUTABLE_NAME}"
    STAGED_EXE="${EXECUTABLE_NAME}"
elif [ -f "${STAGE_DIR}/jvm-mcp-${OS_NAME}-${ARCH_NAME}" ]; then
    chmod +x "${STAGE_DIR}/jvm-mcp-${OS_NAME}-${ARCH_NAME}"
    STAGED_EXE="jvm-mcp-${OS_NAME}-${ARCH_NAME}"
else
    echo "Error: Executable not found in unpacked files at ${STAGE_DIR}" >&2
    exit 1
fi

echo "Deploying JVM-MCP to ${INSTALL_DIR}..."
INSTALL_PARENT="$(dirname "${INSTALL_DIR}")"
mkdir -p "${INSTALL_PARENT}"
if [ -e "${INSTALL_DIR}" ]; then
    BACKUP_DIR="${TMP_DIR}/backup"
    mv "${INSTALL_DIR}" "${BACKUP_DIR}"
fi
mv "${STAGE_DIR}" "${INSTALL_DIR}"

# 7. Create Symlink in BIN_DIR
echo "Creating symlink in ${BIN_DIR}..."
mkdir -p "${BIN_DIR}"
ln -sf "${INSTALL_DIR}/${STAGED_EXE}" "${BIN_DIR}/${EXECUTABLE_NAME}"
BACKUP_DIR=""

# 8. Update PATH in shell configuration if necessary (idempotent with markers)
if [[ ":$PATH:" != *":${BIN_DIR}:"* ]]; then
    echo "Adding ${BIN_DIR} to PATH in shell configuration..."

    MODIFIED_RC=false
    for rc in "${HOME}/.bashrc" "${HOME}/.zshrc"; do
        if [ -f "$rc" ]; then
            if ! grep -q "jvm-mcp" "$rc"; then
                {
                    echo ""
                    echo "# >>> jvm-mcp >>>"
                    echo "export PATH=\"${BIN_DIR}:\$PATH\""
                    echo "# <<< jvm-mcp <<<"
                } >> "$rc"
            fi
            MODIFIED_RC=true
        fi
    done

    if [ "$MODIFIED_RC" = false ]; then
        TARGET_RC="${HOME}/.bashrc"
        if [ "${OS_NAME}" = "macos" ] || [[ "${SHELL:-}" == *"zsh"* ]]; then
            TARGET_RC="${HOME}/.zshrc"
        fi
        touch "$TARGET_RC"
        {
            echo ""
            echo "# >>> jvm-mcp >>>"
            echo "export PATH=\"${BIN_DIR}:\$PATH\""
            echo "# <<< jvm-mcp <<<"
        } >> "$TARGET_RC"
        echo "Configured ${TARGET_RC} with ${BIN_DIR} in PATH"
    fi

    echo "Please restart your terminal or run: source ~/.bashrc (or ~/.zshrc)"
fi

echo "Successfully installed ${EXECUTABLE_NAME} to ${BIN_DIR}"
echo ""
echo "Next step: Run '${EXECUTABLE_NAME} doctor' to verify runtime environment and JVM Attach API capabilities."
