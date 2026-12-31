#!/usr/bin/env bash
# deploy-conf.sh — the shared DATA loader of the deploy.conf machine files:
# deploy/deploy.conf (rig deploy) and vps-hub/deploy.conf (hub deploy). Sourced by
# deploy/deploy.sh, vps-hub/deploy.sh and scripts/deps-check.sh; never run
# directly — it defines one function, _load_deploy_conf. One implementation
# for all three paths: the copies used to drift apart (deps-check.sh carried
# a partial one).
#
# Parsing rules (DATA, never shell code — values are never executed):
#   - blank lines and lines starting with # are skipped;
#   - an optional "export " prefix is stripped;
#   - a line must contain "="; the name is everything before the first "="
#     and must be a strict identifier ([A-Za-z_][A-Za-z0-9_]*), any other
#     line is skipped;
#   - a UTF-8 BOM is NOT supported: the BOM becomes part of the first
#     line's name, the strict identifier rule above rejects it and the
#     FIRST entry of the file is silently lost (identical behaviour to the
#     three pre-loader copies; the example conf files carry no BOM);
#   - ENVIRONMENT wins over the file: a name already set in the environment
#     is never touched (set-but-empty counts as set, ${!name+x});
#   - the value is everything after the first "=": a matching pair of double
#     or single quotes is stripped when the value starts with that quote; an
#     unquoted value drops a trailing " #..." comment and trailing whitespace;
#   - a line assigning several names (A=1 B=2) fills only A (the rest is its
#     value) — nothing beyond the identifier before the first = is assigned;
#   - substitutions $(...), backticks and ; chains in a value stay text and
#     are never run.
#
# The caller resolves the file path and passes it to _load_deploy_conf; its
# own disable variable (RIG_DEPLOY_CONF / HUB_DEPLOY_CONF: /dev/null or empty
# disables the file) stays on the caller side. An empty, missing or
# non-regular path is a no-op (return 0), never an error.

# _load_deploy_conf <path>: load one DATA conf file into the environment.
# Names already set in the environment are kept (ENVIRONMENT wins).
_load_deploy_conf() {
  local conf=${1:-}
  [ -n "$conf" ] && [ -f "$conf" ] || return 0
  local line name value
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line#"${line%%[![:space:]]*}"}
    case "$line" in ''|'#'*) continue ;; esac
    case "$line" in
      export\ *)
        line=${line#export}
        line=${line#"${line%%[![:space:]]*}"}
        ;;
    esac
    case "$line" in
      *=*) ;;
      *) continue ;;
    esac
    name=${line%%=*}
    # strict identifier: a case glob cannot express "only these characters"
    # ([A-Za-z_][A-Za-z0-9_]* would let ANY string through — the trailing *
    # matches anything — and a bad name then crashes the loader at ${!name+x}).
    [[ $name =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || continue
    [ -n "${!name+x}" ] && continue
    value=${line#*=}
    case "$value" in
      \"*) value=${value#\"}; value=${value%%\"*} ;;
      \'*) value=${value#\'}; value=${value%%\'*} ;;
      *)
        # unquoted: a comment starts at the first whitespace+#, trailing
        # whitespace is not part of the value
        value=${value%%[[:space:]]#*}
        value=${value%"${value##*[![:space:]]}"}
        ;;
    esac
    printf -v "$name" '%s' "$value"
    # Dynamic export is the point: $name holds the variable NAME taken from
    # the conf line (SC2163 assumes `export "$x"` is a typo for `export x`).
    # shellcheck disable=SC2163
    export "$name"
  done < "$conf"
}
