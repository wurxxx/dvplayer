//! Bounded, public authoring commands for DVPlayer custom sources.
//!
//! cargo run -p dvplayer-media --example custom_source -- check <source.js>
//! cargo run -p dvplayer-media --example custom_source -- test <source.js> <cases.json>
//! cargo run -p dvplayer-media --example custom_source -- pack <source.js> <output.enc> [--icon icon.png]
//! cargo run -p dvplayer-media --example custom_source -- inspect <source.js|package.enc>
//! cargo run -p dvplayer-media --example custom_source -- verify <package.enc>
//!
//! DVPLAYER_SOURCE_KEY is used only by pack and verify. If it is unset,
//! the core's built-in key fallback is used. Summaries never include script
//! bytes, setting values, or key material. test always disables network.

use std::collections::BTreeMap;
use std::env;
use std::ffi::OsString;
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use dvplayer_media::custom::{crypto, dvplayer, format, js, net, protocol, store};
use dvplayer_media::error::MediaError;
use serde_json::{json, Value};
use zeroize::Zeroizing;

const USAGE: &str = "usage:\n  custom_source check <source.js>\n  custom_source test <source.js> <cases.json>\n  custom_source pack <source.js> <output.enc> [--icon icon.png]\n  custom_source inspect <source.js|package.enc>\n  custom_source verify <package.enc>";
const MAX_PACKAGE_BYTES: usize = crypto::MAX_PLAIN_BYTES + crypto::HEADER_LEN + crypto::TAG_LEN;
const MAX_CASES_BYTES: usize = 1024 * 1024;
const MAX_CASES: usize = 64;
const MAX_HTTP_FIXTURES: usize = 128;
const TEST_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug)]
struct CliError {
    code: String,
    message: String,
}

impl CliError {
    fn new(code: impl Into<String>, message: impl Into<String>) -> Self {
        Self { code: code.into(), message: message.into() }
    }

    fn io(action: &str, error: io::Error) -> Self {
        Self::new("IO_ERROR", format!("{action}: {}", error.kind()))
    }

    fn usage() -> Self {
        Self::new("USAGE", USAGE)
    }
}

impl fmt::Display for CliError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "error [{}] {}", self.code, self.message)
    }
}

impl std::error::Error for CliError {}

impl From<MediaError> for CliError {
    fn from(error: MediaError) -> Self {
        // Core messages can contain script exception text. Keep the stable
        // machine code, but do not echo untrusted messages from the script.
        let code = match &error {
            MediaError::Custom { code, .. } => safe_code(code),
            _ => "CORE_ERROR".to_string(),
        };
        Self::new(code, "core rejected the input")
    }
}

fn safe_code(code: &str) -> String {
    let cleaned = code
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
        .take(64)
        .collect::<String>();
    if cleaned.is_empty() { "CORE_ERROR".to_string() } else { cleaned }
}

type CliResult<T> = Result<T, CliError>;

fn main() {
    if let Err(error) = run() {
        eprintln!("{error}");
        std::process::exit(2);
    }
}

fn run() -> CliResult<()> {
    let args = env::args_os().skip(1).collect::<Vec<OsString>>();
    let Some(command) = args.first().and_then(|arg| arg.to_str()) else {
        return Err(CliError::usage());
    };

    match command {
        "check" if args.len() == 2 => {
            let source = read_bounded(Path::new(&args[1]), js::MAX_SCRIPT_BYTES)?;
            let summary = inspect_source(&source)?;
            emit(json!({ "ok": true, "command": "check", "source": summary }))
        }
        "test" if args.len() == 3 => {
            let result = test_source(Path::new(&args[1]), Path::new(&args[2]))?;
            emit(result)
        }
        "inspect" if args.len() == 2 => {
            let result = inspect_path(Path::new(&args[1]))?;
            emit(result)
        }
        "pack" => {
            let (source_path, output_path, icon_path) = match args.len() {
                3 => (Path::new(&args[1]), Path::new(&args[2]), None),
                5 if args[3].to_str() == Some("--icon") => {
                    (Path::new(&args[1]), Path::new(&args[2]), Some(Path::new(&args[4])))
                }
                _ => return Err(CliError::usage()),
            };
            let result = pack(source_path, output_path, icon_path)?;
            emit(result)
        }
        "verify" if args.len() == 2 => {
            let result = verify(Path::new(&args[1]))?;
            emit(result)
        }
        "help" | "--help" | "-h" if args.len() == 1 => {
            println!("{USAGE}");
            Ok(())
        }
        _ => Err(CliError::usage()),
    }
}

fn read_bounded(path: &Path, limit: usize) -> CliResult<Vec<u8>> {
    let file = File::open(path).map_err(|error| CliError::io("open input", error))?;
    let limit_u64 = limit as u64;
    if file
        .metadata()
        .map_err(|error| CliError::io("inspect input", error))?
        .len()
        > limit_u64
    {
        return Err(CliError::new("INPUT_TOO_LARGE", format!("input exceeds {limit} bytes")));
    }

    // Take the limit before read_to_end, so neither metadata nor a growing
    // file can cause an unbounded allocation. The extra byte detects growth.
    let mut bytes = Vec::new();
    file.take(limit_u64.saturating_add(1))
        .read_to_end(&mut bytes)
        .map_err(|error| CliError::io("read input", error))?;
    if bytes.len() > limit {
        return Err(CliError::new("INPUT_TOO_LARGE", format!("input exceeds {limit} bytes")));
    }
    Ok(bytes)
}

fn source_definition(source: &[u8]) -> CliResult<dvplayer::DvPlayerDefinition> {
    let registered = js::inspect_registration(source, js::REGISTER_TIMEOUT)?;
    let definition = dvplayer::parse_definition(&registered.definition)?;
    definition.ensure_supported()?;
    if !definition.permissions.required_unsupported.is_empty() {
        return Err(CliError::new("UNSUPPORTED", "required protocol capabilities are unavailable"));
    }
    Ok(definition)
}

fn inspect_source(source: &[u8]) -> CliResult<Value> {
    Ok(definition_summary(&source_definition(source)?))
}

fn definition_summary(definition: &dvplayer::DvPlayerDefinition) -> Value {
    json!({
        "id": definition.id.as_str(),
        "name": definition.name.as_str(),
        "version": definition.version.as_str(),
        "schema": definition.schema,
        "revision": definition.revision,
        "features": definition.features,
        "capabilities": definition.capabilities,
        "optionalCapabilities": definition.permissions.optional_capabilities,
        "permissions": {
            "domains": definition.permissions.domains,
            "mediaDomains": definition.permissions.media_domains,
            "imageDomains": definition.permissions.image_domains,
            "requiredUnsupported": definition.permissions.required_unsupported,
        },
        "unsupported": definition.unsupported,
        "settings": definition.settings_fields.len(),
    })
}

fn source_key() -> CliResult<Zeroizing<String>> {
    match env::var("DVPLAYER_SOURCE_KEY") {
        Ok(value) if !value.trim().is_empty() => Ok(Zeroizing::new(value)),
        Ok(_) | Err(env::VarError::NotPresent) => crypto::builtin_key_text().ok_or_else(|| {
            CliError::new("KEY_REQUIRED", "no source key is available")
        }),
        Err(env::VarError::NotUnicode(_)) => Err(CliError::new(
            "INVALID_KEY",
            "DVPLAYER_SOURCE_KEY is not valid UTF-8",
        )),
    }
}

fn create_output(path: &Path) -> CliResult<File> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options
        .open(path)
        .map_err(|error| CliError::io("create output exclusively", error))
}

fn cleanup_failed_output(path: &Path, error: CliError) -> CliError {
    match fs::remove_file(path) {
        Ok(()) => error,
        Err(cleanup) => CliError::new(
            "CLEANUP_FAILED",
            format!("{error}; could not remove partial output: {}", cleanup.kind()),
        ),
    }
}

fn analyze_file(path: &Path, key: &Zeroizing<String>) -> CliResult<format::Analysis> {
    let bytes = read_bounded(path, MAX_PACKAGE_BYTES)?;
    let outcome = format::analyze_input(
        path.to_string_lossy().as_ref(),
        &bytes,
        Some(key),
        false,
        String::new(),
        None,
        None,
        None,
        None,
    )?;
    match outcome {
        format::Outcome::Ready(analysis) => Ok(analysis),
        format::Outcome::Locked { .. } => Err(CliError::new(
            "KEY_REQUIRED",
            "the package could not be opened with the available key",
        )),
    }
}

fn package_summary(analysis: &format::Analysis) -> Value {
    json!({
        "format": analysis.manifest.format.as_str(),
        "responseType": analysis.response_type.as_str(),
        "encrypted": analysis.manifest.encrypted,
        "signaturePresent": analysis.signature_present,
        "containerVersion": analysis.manifest.container_version,
        "packageBytes": analysis.package.len(),
        "sourceBytes": analysis.source_bytes.len(),
        "iconBytes": analysis.icon.len(),
    })
}

fn require_dvplayer(analysis: &format::Analysis) -> CliResult<()> {
    if analysis.manifest.format != "dvplayer" || analysis.response_type != "script" {
        return Err(CliError::new("INVALID_FORMAT", "package is not a DVPlayer script"));
    }
    if !format::can_confirm(&analysis.manifest) {
        return Err(CliError::new("UNSUPPORTED", "package protocol or required capabilities are unavailable"));
    }
    Ok(())
}

fn pack(source_path: &Path, output_path: &Path, icon_path: Option<&Path>) -> CliResult<Value> {
    let source = read_bounded(source_path, js::MAX_SCRIPT_BYTES)?;
    let icon = match icon_path {
        Some(path) => read_bounded(path, crypto::MAX_ICON_BYTES)?,
        None => Vec::new(),
    };
    let summary = inspect_source(&source)?;
    let key_text = source_key()?;
    let key = crypto::parse_key(&key_text)?;
    let sealed = crypto::seal_container_with_icon_v3(
        &source,
        crypto::FormatCode::DvPlayerJs,
        &[],
        &icon,
        &key,
        None,
    )?;

    // create_new is the ownership boundary: an existing path is never
    // truncated, and only this successful creation is cleaned up on failure.
    let mut output = create_output(output_path)?;
    let write_result = output.write_all(&sealed);
    drop(output);
    if let Err(error) = write_result {
        return Err(cleanup_failed_output(
            output_path,
            CliError::io("write output", error),
        ));
    }

    let result = (|| {
        let analysis = analyze_file(output_path, &key_text)?;
        require_dvplayer(&analysis)?;
        let source_match = analysis.source_bytes.as_slice() == source.as_slice();
        let icon_match = analysis.icon.as_slice() == icon.as_slice();
        if !source_match || !icon_match {
            return Err(CliError::new(
                "READBACK_MISMATCH",
                "package readback did not preserve the source and icon",
            ));
        }
        Ok(json!({
            "ok": true,
            "command": "pack",
            "source": summary,
            "package": package_summary(&analysis),
            "readback": {
                "format": analysis.manifest.format.as_str(),
                "sourceMatch": source_match,
                "iconMatch": icon_match,
            },
        }))
    })();

    match result {
        Ok(value) => Ok(value),
        Err(error) => Err(cleanup_failed_output(output_path, error)),
    }
}

fn verify(package_path: &Path) -> CliResult<Value> {
    let key_text = source_key()?;
    let analysis = analyze_file(package_path, &key_text)?;
    require_dvplayer(&analysis)?;
    let summary = inspect_source(&analysis.source_bytes)?;
    Ok(json!({
        "ok": true,
        "command": "verify",
        "source": summary,
        "package": package_summary(&analysis),
        "readback": {
            "analyzed": true,
            "format": analysis.manifest.format.as_str(),
            "encrypted": analysis.manifest.encrypted,
        },
    }))
}

fn inspect_path(path: &Path) -> CliResult<Value> {
    let bytes = read_bounded(path, MAX_PACKAGE_BYTES)?;
    if !crypto::looks_encrypted(&bytes) {
        let summary = inspect_source(&bytes)?;
        return Ok(json!({
            "ok": true,
            "command": "inspect",
            "source": summary,
            "package": {
                "encrypted": false,
                "packageBytes": bytes.len(),
                "fingerprint": store::sha256_hex(&bytes),
            },
        }));
    }
    if bytes.len() < crypto::HEADER_LEN + crypto::TAG_LEN {
        return Err(CliError::new("CORRUPT", "encrypted package header is truncated"));
    }
    let version = bytes[5];
    if !matches!(version, crypto::CONTAINER_VERSION | crypto::CONTAINER_VERSION_WITH_ICON | crypto::CONTAINER_VERSION_V3) {
        return Err(CliError::new("UNSUPPORTED", "unsupported DVENC version"));
    }
    if bytes[6] != crypto::SUITE_XCHACHA20_POLY1305 {
        return Err(CliError::new("UNSUPPORTED", "unsupported encryption suite"));
    }
    let flags = bytes[7];
    let allowed_flags = if version == crypto::CONTAINER_VERSION { 0x01 } else { 0x03 };
    if flags & !allowed_flags != 0 {
        return Err(CliError::new("UNSUPPORTED", "unsupported package flags"));
    }
    let plain_len = u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]) as usize;
    if plain_len > crypto::MAX_PLAIN_BYTES || bytes.len() != crypto::HEADER_LEN + plain_len + crypto::TAG_LEN {
        return Err(CliError::new("CORRUPT", "package length does not match its header"));
    }
    Ok(json!({
        "ok": true,
        "command": "inspect",
        "locked": true,
        "package": {
            "encrypted": true,
            "containerVersion": version,
            "suite": bytes[6],
            "signaturePresent": flags & 0x01 != 0,
            "iconPresent": flags & 0x02 != 0,
            "packageBytes": bytes.len(),
            "declaredPlainBytes": plain_len,
            "fingerprint": store::sha256_hex(&bytes),
        },
    }))
}

fn capabilities_json(definition: &dvplayer::DvPlayerDefinition) -> Value {
    let mut map = serde_json::Map::new();
    for capability in definition
        .capabilities
        .iter()
        .chain(definition.permissions.optional_capabilities.iter())
    {
        map.insert(capability.clone(), Value::Bool(true));
    }
    Value::Object(map)
}

fn fixture_error(message: impl Into<String>) -> CliError {
    CliError::new("INVALID_FIXTURE", message)
}

fn parse_http_fixtures(fixture: &serde_json::Map<String, Value>) -> CliResult<Vec<net::HttpFixture>> {
    let Some(value) = fixture.get("http") else {
        return Ok(Vec::new());
    };
    let entries = value
        .as_array()
        .ok_or_else(|| fixture_error("http must be an array"))?;
    if entries.len() > MAX_HTTP_FIXTURES {
        return Err(fixture_error("http fixtures exceed the count limit"));
    }
    let mut out = Vec::with_capacity(entries.len());
    for entry in entries {
        let obj = entry
            .as_object()
            .ok_or_else(|| fixture_error("each HTTP fixture must be an object"))?;
        let method = obj.get("method").and_then(Value::as_str).unwrap_or("GET");
        let url = obj
            .get("url")
            .and_then(Value::as_str)
            .ok_or_else(|| fixture_error("HTTP fixture url must be a string"))?;
        let status = obj.get("status").and_then(Value::as_u64).unwrap_or(200);
        if status > u16::MAX as u64 {
            return Err(fixture_error("HTTP fixture status is out of range"));
        }
        let mut headers = BTreeMap::new();
        if let Some(value) = obj.get("headers") {
            let map = value
                .as_object()
                .ok_or_else(|| fixture_error("HTTP fixture headers must be an object"))?;
            for (key, value) in map {
                let text = match value {
                    Value::String(text) => text.clone(),
                    Value::Number(number) => number.to_string(),
                    Value::Bool(flag) => flag.to_string(),
                    _ => return Err(fixture_error("HTTP fixture header values must be scalar")),
                };
                headers.insert(key.clone(), text);
            }
        }
        let body = match (obj.get("body"), obj.get("bodyBase64")) {
            (Some(_), Some(_)) => {
                return Err(fixture_error("HTTP fixture accepts only one of body or bodyBase64"));
            }
            (Some(Value::String(text)), None) => text.as_bytes().to_vec(),
            (Some(value), None) => serde_json::to_vec(value)
                .map_err(|_| fixture_error("HTTP fixture body could not be serialized"))?,
            (None, Some(value)) => {
                let text = value
                    .as_str()
                    .ok_or_else(|| fixture_error("HTTP fixture bodyBase64 must be a string"))?;
                crypto::decode_b64(text)?
            }
            (None, None) => Vec::new(),
        };
        out.push(net::HttpFixture::new(
            method,
            url,
            status as u16,
            headers,
            body,
        )?);
    }
    Ok(out)
}

fn test_source(source_path: &Path, cases_path: &Path) -> CliResult<Value> {
    let source = read_bounded(source_path, js::MAX_SCRIPT_BYTES)?;
    let definition = source_definition(&source)?;
    let fixture_bytes = read_bounded(cases_path, MAX_CASES_BYTES)?;
    let fixture: Value = serde_json::from_slice(&fixture_bytes)
        .map_err(|_| fixture_error("cases file is not valid JSON"))?;
    let fixture_obj = fixture.as_object().ok_or_else(|| fixture_error("cases file must be an object"))?;
    let http_fixtures = parse_http_fixtures(fixture_obj)?;
    let http_fixture_count = http_fixtures.len();
    let provided = fixture_obj
        .get("settings")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    let settings_map = format::validate_settings(&definition.settings_fields, &provided)?;
    let mut initial_state = store::InstanceState::default();
    initial_state.settings = settings_map.clone();
    let settings = serde_json::to_value(settings_map)
        .map_err(|_| CliError::new("OUTPUT_ERROR", "could not serialize test settings"))?;
    let cases = fixture_obj
        .get("cases")
        .and_then(Value::as_array)
        .ok_or_else(|| fixture_error("cases must be an array"))?;
    if cases.is_empty() || cases.len() > MAX_CASES {
        return Err(fixture_error("cases must contain between 1 and 64 entries"));
    }

    let state = Arc::new(Mutex::new(initial_state));
    let instance = js::JsInstance::new(js::ScriptKind::DvPlayer, source, state);
    let caps = capabilities_json(&definition);
    // Fixture mode is always enabled, including an empty fixture table: a
    // missing match is an error and can never fall back to a real request.
    let policy = net::NetworkPolicy::new(Vec::new(), false, String::new())
        .with_fixtures(http_fixtures);
    let mut passed = 0usize;

    for (index, case) in cases.iter().enumerate() {
        let case_obj = case.as_object().ok_or_else(|| fixture_error("each case must be an object"))?;
        let method_name = case_obj
            .get("method")
            .and_then(Value::as_str)
            .ok_or_else(|| fixture_error("case method must be a string"))?;
        let method = protocol::Method::parse(method_name)
            .ok_or_else(|| fixture_error("case method is not part of the protocol"))?;
        let request = case_obj.get("request").cloned().unwrap_or_else(|| json!({}));
        if !request.is_object() {
            return Err(fixture_error("case request must be an object"));
        }
        if definition.schema == protocol::SCHEMA_V2 {
            protocol::validate_request(method, &request)?;
        }
        let expected = case_obj.get("expect");
        let expected_error = case_obj.get("expectError").and_then(Value::as_str);
        if expected.is_some() == expected_error.is_some() {
            return Err(fixture_error("each case needs exactly one of expect or expectError"));
        }
        if let Some(code) = expected_error {
            if code.is_empty()
                || code.len() > 64
                || !code.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
            {
                return Err(fixture_error("expectError must be a stable error code"));
            }
        }

        let result = instance.call(
            method.as_str(),
            request,
            settings.clone(),
            caps.clone(),
            definition.schema == protocol::SCHEMA_V2,
            policy.clone(),
            net::CancelToken::new(),
            TEST_TIMEOUT,
        );
        match result {
            Ok(value) => {
                if definition.schema == protocol::SCHEMA_V2 {
                    if let Err(error) = protocol::validate_response(method, &value) {
                        let code = match &error {
                            MediaError::Custom { code, .. } => safe_code(code),
                            _ => "CORE_ERROR".to_string(),
                        };
                        return Err(CliError::new(
                            code,
                            format!("case {} ({}) returned an invalid protocol response", index + 1, method.as_str()),
                        ));
                    }
                }
                if expected_error.is_some() || expected.is_some_and(|want| want != &value) {
                    return Err(CliError::new(
                        "TEST_FAILED",
                        format!("case {} ({}) did not match the fixture", index + 1, method.as_str()),
                    ));
                }
            }
            Err(error) => {
                let code = match &error {
                    MediaError::Custom { code, .. } => safe_code(code),
                    _ => "CORE_ERROR".to_string(),
                };
                match expected_error {
                    Some(expected_code) if code == expected_code => {}
                    Some(_) => {
                        return Err(CliError::new(
                            "TEST_FAILED",
                            format!("case {} ({}) returned {}", index + 1, method.as_str(), code),
                        ));
                    }
                    None => {
                        return Err(CliError::new(
                            code,
                            format!("case {} ({}) failed", index + 1, method.as_str()),
                        ));
                    }
                }
            }
        }
        passed += 1;
    }

    Ok(json!({
        "ok": true,
        "command": "test",
        "passed": passed,
        "total": cases.len(),
        "httpFixtures": http_fixture_count,
        "network": "disabled",
    }))
}

fn emit(value: Value) -> CliResult<()> {
    let text = serde_json::to_string(&value)
        .map_err(|_| CliError::new("OUTPUT_ERROR", "could not serialize summary"))?;
    println!("{text}");
    Ok(())
}
