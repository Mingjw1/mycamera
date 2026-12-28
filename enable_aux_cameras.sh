#!/usr/bin/env bash
# MyCamera AUX camera root whitelist helper (macOS / Linux / Git Bash)
# Usage:
#   ./enable_aux_cameras.sh            # grant AUX camera whitelist with root
#   ./enable_aux_cameras.sh --restore  # restore the first values captured on the device
#
# Line endings: this file is kept LF via .gitattributes. If an older checkout has CRLF,
# run `dos2unix enable_aux_cameras.sh` or use `bash enable_aux_cameras.sh`.
# Backup path on device: /data/local/tmp/aux_prop_backup.txt (root-only, created once).

set -u

MAX_PROP_LENGTH=91
MY_PKG="com.mingjw.camera"
FALLBACK_PROP_VALUE="com.android.camera,com.mingjw.camera"
DEVICE_BACKUP="/data/local/tmp/aux_prop_backup.txt"
PROPS=(
  "vendor.camera.aux.packagelist"
  "persist.vendor.camera.aux.packagelist"
  "camera.aux.packagelist"
)

MODE="${1:-grant}"
case "$MODE" in
  ""|grant|--grant|-g) MODE="grant" ;;
  restore|--restore|-r) MODE="restore" ;;
  -h|--help|help)
    echo "Usage: $0 [grant|--restore]"
    exit 0
    ;;
  *)
    echo "ERROR: unknown option '$MODE' (expected grant or --restore)"
    exit 2
    ;;
esac

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: adb was not found in PATH."
  exit 1
fi
if ! adb get-state >/dev/null 2>&1; then
  echo "ERROR: no ready Android device detected by adb."
  exit 1
fi

trim() {
  local s="$1"
  s="${s#"${s%%[![:space:]]*}"}"
  s="${s%"${s##*[![:space:]]}"}"
  printf '%s' "$s"
}

contains_token() {
  local list=",$1,"
  local token="$2"
  [[ "$list" == *",$token,"* ]]
}

# Mirrors AuxCameraManager.computeSafePropValue and guarantees length <= 91 for all input.
compute_safe_prop_value() {
  local current="$1"
  local pkg="$MY_PKG"
  local raw token existing lower found
  local -a tokens=()
  local -a candidate_tokens=()
  local -a pruned=()

  if contains_token "$current" "$pkg" && [[ ${#current} -le $MAX_PROP_LENGTH ]]; then
    printf '%s' "$current"
    return
  fi

  local IFS=','
  for raw in $current; do
    token="$(trim "$raw")"
    [[ -z "$token" ]] && continue
    [[ "$token" =~ ^[A-Za-z0-9._-]+$ ]] || continue
    found=0
    for existing in "${tokens[@]}"; do
      if [[ "$existing" == "$token" ]]; then
        found=1
        break
      fi
    done
    [[ $found -eq 0 ]] && tokens+=("$token")
  done

  candidate_tokens=("${tokens[@]}")
  found=0
  for existing in "${candidate_tokens[@]}"; do
    [[ "$existing" == "$pkg" ]] && found=1
  done
  [[ $found -eq 0 ]] && candidate_tokens+=("$pkg")

  local candidate="${candidate_tokens[*]}"
  if [[ ${#candidate} -le $MAX_PROP_LENGTH ]]; then
    printf '%s' "$candidate"
    return
  fi

  for token in "${tokens[@]}"; do
    [[ "$token" == "$pkg" ]] && continue
    lower="$(printf '%s' "$token" | tr '[:upper:]' '[:lower:]')"
    if [[ "$lower" == *"android.camera"* || "$lower" == *"snapcam"* ]]; then
      found=0
      for existing in "${pruned[@]}"; do
        [[ "$existing" == "$token" ]] && found=1
      done
      [[ $found -eq 0 ]] && pruned+=("$token")
    fi
  done
  pruned+=("$pkg")
  local pruned_value="${pruned[*]}"
  if [[ ${#pruned_value} -le $MAX_PROP_LENGTH ]]; then
    printf '%s' "$pruned_value"
    return
  fi

  printf '%s' "$FALLBACK_PROP_VALUE"
}

read_device_prop() {
  local key="$1"
  adb shell getprop "$key" 2>/dev/null | tr -d '\r' | head -n 1
}

validate_original_value() {
  local key="$1"
  local value="$2"
  if [[ ! "$value" =~ ^[A-Za-z0-9._,-]*$ ]]; then
    echo "ERROR: $key contains unexpected characters; refusing unsafe shell embedding."
    echo "       value: [$value]"
    return 1
  fi
  if [[ ${#value} -gt $MAX_PROP_LENGTH ]]; then
    echo "ERROR: $key is longer than $MAX_PROP_LENGTH characters. Refusing to modify it."
    return 1
  fi
  return 0
}

# pkill -f cameraserver would otherwise match "sh -c ...pkill -f cameraserver..." and kill the
# invoking shell. Feeding the exact command through stdin keeps it out of su/sh argv.
restart_cameraserver() {
  if printf '%s\n' 'pkill -f cameraserver || killall cameraserver' | adb shell "su 0 sh" >/dev/null 2>&1; then
    return 0
  fi
  # Fallback for adb builds that do not forward stdin in command mode. The pkill may terminate
  # the remote shell after signalling cameraserver, so do not treat that exit status as fatal.
  adb shell "su 0 sh -c 'pkill -f cameraserver || killall cameraserver'" >/dev/null 2>&1 || true
}

restore_mode() {
  echo "== Restoring original AUX camera properties from $DEVICE_BACKUP =="
  local remote
  remote="BACKUP=$DEVICE_BACKUP; "
  remote+='[ -f $BACKUP ] || { echo backup_not_found >&2; exit 2; }; '
  remote+='while IFS== read -r k v; do case $k in vendor.camera.aux.packagelist|persist.vendor.camera.aux.packagelist|camera.aux.packagelist) setprop $k ""$v || exit 1;; esac; done < $BACKUP; '
  remote+='rm -f $BACKUP'

  local output
  if ! output="$(adb shell "su 0 sh -c '$remote'" 2>&1)"; then
    echo "ERROR: restore failed (root unavailable, permission denied, or backup missing)."
    [ -n "$output" ] && echo "$output"
    exit 1
  fi

  restart_cameraserver
  echo "OK: original AUX properties restored and cameraserver restarted."
  echo "    If the backup was empty for a property, that property has been cleared."
}

grant_mode() {
  echo "== MyCamera AUX camera root whitelist =="
  echo "Package: $MY_PKG | Max property length: $MAX_PROP_LENGTH"

  local -a originals=()
  local -a safe_values=()
  local i key current safe

  for i in "${!PROPS[@]}"; do
    key="${PROPS[$i]}"
    current="$(read_device_prop "$key")"
    if ! validate_original_value "$key" "$current"; then
      exit 1
    fi
    safe="$(compute_safe_prop_value "$current")"
    if [[ ${#safe} -gt $MAX_PROP_LENGTH ]]; then
      echo "ERROR: internal length guard failed for $key"
      exit 1
    fi
    originals+=("$current")
    safe_values+=("$safe")
    echo "  $key"
    echo "    current: [${#current}] ${current:-<empty>}"
    echo "    write  : [${#safe}] $safe"
  done

  local remote="BACKUP=$DEVICE_BACKUP; "
  remote+="if [ ! -f \$BACKUP ]; then "
  remote+='printf %s\\n '
  remote+="${PROPS[0]}=${originals[0]} ${PROPS[1]}=${originals[1]} ${PROPS[2]}=${originals[2]}"
  remote+=" > \$BACKUP; chmod 600 \$BACKUP || exit 1; fi; "
  for i in "${!PROPS[@]}"; do
    remote+="setprop ${PROPS[$i]} ${safe_values[$i]} || exit 1; "
  done

  local output
  if ! output="$(adb shell "su 0 sh -c '$remote'" 2>&1)"; then
    echo "ERROR: root write failed (su unavailable, permission denied, or setprop rejected)."
    [ -n "$output" ] && echo "$output"
    exit 1
  fi

  for i in "${!PROPS[@]}"; do
    key="${PROPS[$i]}"
    current="$(read_device_prop "$key")"
    if [[ "$current" != "${safe_values[$i]}" ]]; then
      echo "ERROR: verification failed for $key"
      echo "       expected: ${safe_values[$i]}"
      echo "       actual  : $current"
      exit 1
    fi
  done

  restart_cameraserver
  echo "OK: AUX whitelist applied to all three properties and cameraserver restarted."
  echo "    Original values are backed up at $DEVICE_BACKUP (created only on first run)."
  echo "    To restore: $0 --restore"
}

if [[ "$MODE" == "restore" ]]; then
  restore_mode
else
  grant_mode
fi