import Foundation
import DvCoreC

/// 网盘目录手动刮削的 Swift 绑定。
///
/// 只把当前已经加载到界面的条目交给核心，不重新列目录、不访问网盘。
public enum CloudScrape {
    public static func run(_ payload: [String: Any]) -> [String: Any] {
        guard JSONSerialization.isValidJSONObject(payload),
              let data = try? JSONSerialization.data(withJSONObject: payload),
              let json = String(data: data, encoding: .utf8) else {
            return ["ok": false, "error": "参数无法序列化"]
        }
        let result: [String: Any] = json.withCString { pointer in
            guard let raw = dv_scrape_run(pointer) else {
                return ["ok": false, "error": "核心没有返回"]
            }
            defer { dv_string_free(raw) }
            let text = String(cString: raw)
            guard let data = text.data(using: .utf8),
                  let value = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                return ["ok": false, "error": "核心返回不是 JSON"]
            }
            return value
        }
        return result
    }
}
