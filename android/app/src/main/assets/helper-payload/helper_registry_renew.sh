#!/usr/bin/env bash
# Root-only renewal and reconciliation for the enrollment listener on 443.
set -euo pipefail
set +x

registry_reconcile_certificate() (
    local lineage=$1 bundle="$CREDENTIAL_DIR/enrollment.pem" service=tg-helper-enroll.service
    local changed=false
    registry_check_certificate_destination || return 1
    staged=$(mktemp -d "$CREDENTIAL_DIR/.enrollment-update.XXXXXXXX") || return 1
    trap 'rm -rf -- "$staged"' EXIT
    registry_stage_certificate "$lineage" "$staged/next.pem" "$INSTALL_DIR/venv/bin/python" || return 1
    if ! cmp -s -- "$staged/next.pem" "$bundle" \
            || [[ "$(stat -c '%u:%g:%a' "$staged/next.pem")" != "$(stat -c '%u:%g:%a' "$bundle")" ]]; then
        if [[ -f "$bundle" ]]; then
            cp -p -- "$bundle" "$staged/previous.pem" || return 1
        fi
        mv -fT -- "$staged/next.pem" "$bundle" || return 1
        changed=true
    fi

    # Keep an intentionally stopped listener stopped. An enabled failed unit
    # can recover on the next timer tick even when ACME issuance was skipped.
    if ! systemctl is-active --quiet "$service" \
            && ! { systemctl is-failed --quiet "$service" && systemctl is-enabled --quiet "$service"; }; then
        return 0
    fi
    if [[ "$changed" == false ]] && registry_wait_proof "$INSTALL_DIR" "$CREDENTIAL_DIR/server.crt"; then
        return 0
    fi
    if timeout 20s systemctl restart "$service" && registry_wait_proof "$INSTALL_DIR" "$CREDENTIAL_DIR/server.crt"; then
        return 0
    fi
    if [[ -f "$staged/previous.pem" ]]; then
        mv -fT -- "$staged/previous.pem" "$bundle" \
            && timeout 20s systemctl restart "$service" \
            && registry_wait_proof "$INSTALL_DIR" "$CREDENTIAL_DIR/server.crt" \
            || { die "Enrollment certificate rollback needs owner review"; return 1; }
    fi
    die "The renewed enrollment certificate could not be activated"
)

renew_main() {
    local configured_name=${REGISTRY_CERT_NAME:-} configured_ip=${PUBLIC_IP:-} lineage
    local lock_status=0 renew_status=0
    [[ $EUID -eq 0 && "$configured_name" =~ ^tg-helper-ip-[a-f0-9]{16}$ && -n "$configured_ip" ]] \
        || { echo "Missing root access or managed enrollment certificate settings" >&2; return 1; }
    lineage="/etc/letsencrypt/live/$configured_name"
    [[ -z "${RENEWED_LINEAGE:-}" || "$RENEWED_LINEAGE" == "$lineage" ]] \
        || { echo "Unexpected Certbot enrollment lineage" >&2; return 1; }
    . "$(dirname -- "${BASH_SOURCE[0]}")/deploy_helper.sh"
    PUBLIC_IP=$configured_ip
    REGISTRY_CERT_NAME=$configured_name
    umask 077
    acquire_install_lock || lock_status=$?
    [[ "$lock_status" != 75 ]] || return 0
    [[ "$lock_status" == 0 ]] || return "$lock_status"

    if [[ -z "${RENEWED_LINEAGE:-}" ]]; then
        timeout --kill-after=5s 150s "$INSTALL_DIR/venv/bin/certbot" renew --cert-name "$configured_name" \
            --non-interactive --no-random-sleep-on-renew || renew_status=$?
    fi
    # Read the live lineage on every run, even if Certbot skipped issuance or
    # failed. A previous ACME success may have outlived local activation.
    registry_reconcile_certificate "$lineage" || return 1
    return "$renew_status"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    renew_main
fi
