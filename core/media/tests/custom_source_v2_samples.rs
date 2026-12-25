use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use dvplayer_media::custom::{api, crypto, format, store};
use serde_json::{json, Value};

const VOD: &[u8] = include_bytes!("../../../samples/custom-source/v2/vod.js");
const LIVE: &[u8] = include_bytes!("../../../samples/custom-source/v2/live.js");

fn pack(source: &[u8]) -> Vec<u8> {
    let key_text = crypto::builtin_key_text().expect("public built-in key");
    let key = crypto::parse_key(&key_text).unwrap();
    crypto::seal_container_with_icon_v3(
        source,
        crypto::FormatCode::DvPlayerJs,
        &[],
        &[],
        &key,
        None,
    )
    .unwrap()
}

fn call(op: &str, payload: Value) -> Value {
    api::call(op, &payload.to_string(), None)
        .unwrap_or_else(|error| panic!("{op} failed: {error}"))
}

fn preview(data_dir: &str, name: &str, package: &[u8]) -> Value {
    call(
        "preview",
        json!({
            "dataDir": data_dir,
            "source": "file",
            "name": name,
            "contentBase64": B64.encode(package),
        }),
    )
}

fn reopen(data_dir: &str, asset_id: &str, expected_source: &[u8]) {
    let bytes = std::fs::read(store::package_path(data_dir, asset_id)).unwrap();
    let outcome = format::analyze_input(
        "reopen.enc",
        &bytes,
        None,
        false,
        String::new(),
        None,
        None,
        None,
        None,
    )
    .unwrap();
    match outcome {
        format::Outcome::Ready(analysis) => {
            assert_eq!(analysis.manifest.container_version, 3);
            assert_eq!(analysis.manifest.schema, 2);
            assert_eq!(analysis.manifest.revision, 1);
            assert_eq!(analysis.source_bytes.as_slice(), expected_source);
        }
        format::Outcome::Locked { .. } => panic!("public package unexpectedly stayed locked"),
    }
}

#[test]
fn public_samples_import_update_and_reopen_offline() {
    for (name, source) in [("vod", VOD), ("live", LIVE)] {
        let dir = tempfile::tempdir().unwrap();
        let data_dir = dir.path().to_string_lossy().to_string();
        let instance_id = format!("{name}-instance");
        let package = pack(source);
        let initial_preview = preview(&data_dir, &format!("{name}.enc"), &package);
        assert_eq!(initial_preview["canConfirm"], true);
        assert_eq!(initial_preview["containerVersion"], 3);
        assert_eq!(initial_preview["schema"], 2);
        assert_eq!(initial_preview["revision"], 1);

        let confirmed = call(
            "confirm",
            json!({
                "dataDir": data_dir,
                "stagingId": initial_preview["stagingId"].as_str().unwrap(),
                "sourceId": instance_id,
                "name": name,
            }),
        );
        let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
        assert_eq!(confirmed["sourceConfig"]["id"].as_str(), Some(instance_id.as_str()));
        reopen(&data_dir, &asset_id, source);

        let info = call(
            "instanceInfo",
            json!({ "dataDir": data_dir, "assetId": asset_id, "instanceId": instance_id }),
        );
        assert_eq!(info["manifest"]["definitionId"].as_str(), confirmed["manifest"]["definitionId"].as_str());
        if name == "vod" {
            assert_eq!(info["settings"]["region"].as_str(), Some("us"));

            call(
                "updateSettings",
                json!({
                    "dataDir": data_dir,
                    "assetId": asset_id,
                    "instanceId": instance_id,
                    "settings": { "region": "eu" },
                }),
            );
            let old_fingerprint = store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint;
            let updated_source = String::from_utf8(VOD.to_vec())
                .unwrap()
                .replacen("version: \"1.0.0\"", "version: \"1.0.1\"", 1);
            assert_ne!(updated_source.as_bytes(), VOD);
            let updated_package = pack(updated_source.as_bytes());
            let updated_preview = preview(&data_dir, "vod-update.enc", &updated_package);
            let pending = call(
                "updateAsset",
                json!({
                    "dataDir": data_dir,
                    "assetId": asset_id,
                    "stagingId": updated_preview["stagingId"].as_str().unwrap(),
                }),
            );
            assert_eq!(pending["updated"], false);
            assert_eq!(pending["requiresConfirmation"], true);
            assert_eq!(store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint, old_fingerprint);
            reopen(&data_dir, &asset_id, VOD);

            let done = call(
                "updateAsset",
                json!({
                    "dataDir": data_dir,
                    "assetId": asset_id,
                    "stagingId": updated_preview["stagingId"].as_str().unwrap(),
                    "confirmChanges": true,
                }),
            );
            assert_eq!(done["updated"], true);
            let manifest = store::read_manifest(&data_dir, &asset_id).unwrap();
            assert_eq!(manifest.version, "1.0.1");
            assert_eq!(manifest.previous_fingerprint.as_deref(), Some(old_fingerprint.as_str()));
            reopen(&data_dir, &asset_id, updated_source.as_bytes());

            let info = call(
                "instanceInfo",
                json!({ "dataDir": data_dir, "assetId": asset_id, "instanceId": instance_id }),
            );
            assert_eq!(info["manifest"]["version"].as_str(), Some("1.0.1"));
            assert_eq!(info["settings"]["region"].as_str(), Some("eu"));
        }
    }
}

#[test]
fn unsupported_update_preserves_existing_asset() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let initial_preview = preview(&data_dir, "vod.enc", &pack(VOD));
    assert_eq!(initial_preview["canConfirm"], true);
    let confirmed = call(
        "confirm",
        json!({
            "dataDir": data_dir,
            "stagingId": initial_preview["stagingId"].as_str().unwrap(),
            "sourceId": "vod-instance",
            "name": "vod",
        }),
    );
    let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
    let old_fingerprint = store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint;

    let updated_source = String::from_utf8(VOD.to_vec())
        .unwrap()
        .replacen("revision: 1", "revision: 99", 1);
    assert_ne!(updated_source.as_bytes(), VOD);
    let updated_preview = preview(&data_dir, "vod-unsupported.enc", &pack(updated_source.as_bytes()));
    assert_eq!(updated_preview["canConfirm"], false);
    let error = api::call(
        "updateAsset",
        &json!({
            "dataDir": data_dir,
            "assetId": asset_id,
            "stagingId": updated_preview["stagingId"].as_str().unwrap(),
            "confirmChanges": true,
        })
        .to_string(),
        None,
    )
    .unwrap_err();
    assert!(error.to_string().contains("不受支持"), "{error}");
    assert_eq!(store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint, old_fingerprint);
    reopen(&data_dir, &asset_id, VOD);
}
