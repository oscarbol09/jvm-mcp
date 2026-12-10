#!/usr/bin/env bash
set -euo pipefail

# Configuration
BIN_DIR="${HOME}/.local/bin"
EXECUTABLE_NAME="jvm-mcp"
INSTALL_DIR="${HOME}/.local/share/jvm-mcp"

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
            echo "JVM-MCP Uninstaller"
            echo "Usage: uninstall.sh [options]"
            echo ""
            echo "Options:"
            echo "  --install-dir <dir>  Installation directory (default: ~/.local/share/jvm-mcp)"
            echo "  --bin-dir <dir>      Binary symlink directory (default: ~/.local/bin)"
            echo "  --help, -h           Show this help message"
            exit 0
            ;;
        *)
            echo "Error: Unknown argument '$1'. Use --help for usage." >&2
            exit 1
            ;;
    esac
done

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

# Remove only complete blocks that the installer added. Never truncate a shell
# profile if a user has edited or accidentally removed one of the markers.
clean_shell_profiles() {
    local rc temp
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
            return 1
        fi
    done
}

echo "Uninstalling JVM-MCP..."

if [ -L "${BIN_DIR}/${EXECUTABLE_NAME}" ] || [ -f "${BIN_DIR}/${EXECUTABLE_NAME}" ]; then
    rm -f "${BIN_DIR}/${EXECUTABLE_NAME}"
    echo "Removed symlink from ${BIN_DIR}/${EXECUTABLE_NAME}"
fi

if [ -d "${INSTALL_DIR}" ]; then
    rm -rf "${INSTALL_DIR}"
    echo "Removed installation files from ${INSTALL_DIR}"
fi

clean_shell_profiles

echo "JVM-MCP has been completely uninstalled from Linux/macOS."
