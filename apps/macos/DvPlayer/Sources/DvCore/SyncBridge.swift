import Foundation
import DvCoreC

/// WebDAV 同步 / 手动刮削的 Swift 绑定。
///
/// 核心是阻塞调用，必须在后台线程跑（这里不切线程，调用方负责）。
public enum SyncBridge {
    /// `dv_sync_call` 返回 `{ok,data|error,code}`。
    public static func sync(op: String, payload: [String: Any]) -> [String: Any] {
        call(op: op, payload: payload) { opPtr, payloadPtr in
            dv_sync_call(opPtr, payloadPtr)
        }
    }

    public static func scrapeRun(_ payload: [String: Any]) -> [String: Any] {
        call(payload) { dv_scrape_run($0) }
    }

    public static func scrapeSource(_ payload: [String: Any]) -> [String: Any] {
        call(payload) { dv_scrape_source($0) }
    }

    public static func scrapeSync(_ payload: [String: Any]) -> [String: Any] {
        call(payload) { dv_scrape_sync($0) }
    }

    public static func progressSync(_ payload: [String: Any]) -> [String: Any] {
        call(payload) { dv_progress_sync($0) }
    }

    private static func call(
        op: String,
        payload: [String: Any],
        body: (UnsafePointer<CChar>, UnsafePointer<CChar>) -> UnsafeMutablePointer<CChar>?
    ) -> [String: Any] {
        let json = encode(payload)
        return json.withCString { payloadPtr in
            op.withCString { opPtr in
                guard let pointer = body(opPtr, payloadPtr) else {
                    return ["ok": false, "error": "核心没有返回"]
                }
                defer { dv_string_free(pointer) }
                return decode(String(cString: pointer))
            }
        }
    }

    private static func call(
        _ payload: [String: Any],
        body: (UnsafePointer<CChar>) -> UnsafeMutablePointer<CChar>?
    ) -> [String: Any] {
        let json = encode(payload)
        return json.withCString { pointer in
            guard let result = body(pointer) else {
                return ["ok": false, "error": "核心没有返回"]
            }
            defer { dv_string_free(result) }
            return decode(String(cString: result))
        }
    }

    static func encode(_ value: Any) -> String {
        guard JSONSerialization.isValidJSONObject(value),
              let data = try? JSONSerialization.data(withJSONObject: value),
              let text = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return text
    }

    static func decode(_ text: String) -> [String: Any] {
        guard let data = text.data(using: .utf8),
              let value = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return ["ok": false, "error": "核心返回不是 JSON"]
        }
        return value
    }

    /// 把 Codable 结构转成 JSON 对象；失败返回 nil。
    public static func object<T: Encodable>(_ value: T) -> Any? {
        let encoder = JSONEncoder()
        guard let data = try? encoder.encode(value),
              let object = try? JSONSerialization.jsonObject(with: data) else {
            return nil
        }
        return object
    }

    public static func decodeObject<T: Decodable>(_ type: T.Type, from value: Any) -> T? {
        guard let data = try? JSONSerialization.data(withJSONObject: value) else { return nil }
        return try? JSONDecoder().decode(T.self, from: data)
    }
}
