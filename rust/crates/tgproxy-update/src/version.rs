use std::cmp::Ordering;

use crate::VerifyError;

type Parts<'a> = ([&'a str; 3], Option<&'a str>);

pub(crate) fn version_parts(version: &str) -> Result<Parts<'_>, VerifyError> {
    if version.len() > 128 {
        return Err(VerifyError::Version);
    }
    let (release, prerelease) = version
        .split_once('-')
        .map_or((version, None), |(release, suffix)| (release, Some(suffix)));
    let mut fields = release.split('.');
    let mut release = [""; 3];
    for field in &mut release {
        *field = fields.next().ok_or(VerifyError::Version)?;
        if !is_number(field) || leading_zero(field) {
            return Err(VerifyError::Version);
        }
    }
    if fields.next().is_some() {
        return Err(VerifyError::Version);
    }
    if let Some(suffix) = prerelease {
        for field in suffix.split('.') {
            if field.is_empty()
                || !field
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-')
                || (is_number(field) && leading_zero(field))
            {
                return Err(VerifyError::Version);
            }
        }
    }
    Ok((release, prerelease))
}

fn is_number(field: &str) -> bool {
    !field.is_empty() && field.bytes().all(|c| c.is_ascii_digit())
}

fn leading_zero(field: &str) -> bool {
    field.len() > 1 && field.starts_with('0')
}

fn compare_number(left: &str, right: &str) -> Ordering {
    // Both strings contain ASCII digits without leading zeroes, so this avoids integer overflow.
    left.len().cmp(&right.len()).then_with(|| left.cmp(right))
}

/// Compare the strict SemVer form used in publisher-signed Windows manifests.
pub fn version_is_newer(left: &str, right: &str) -> Result<bool, VerifyError> {
    let (left_release, left_suffix) = version_parts(left)?;
    let (right_release, right_suffix) = version_parts(right)?;
    for (x, y) in left_release.into_iter().zip(right_release) {
        let order = compare_number(x, y);
        if order != Ordering::Equal {
            return Ok(order == Ordering::Greater);
        }
    }
    let (Some(left), Some(right)) = (left_suffix, right_suffix) else {
        return Ok(left_suffix.is_none() && right_suffix.is_some());
    };
    let mut right = right.split('.');
    for x in left.split('.') {
        let Some(y) = right.next() else {
            return Ok(true);
        };
        let order = match (is_number(x), is_number(y)) {
            (true, true) => compare_number(x, y),
            (true, false) => Ordering::Less,
            (false, true) => Ordering::Greater,
            (false, false) => x.cmp(y),
        };
        if order != Ordering::Equal {
            return Ok(order == Ordering::Greater);
        }
    }
    Ok(false)
}
