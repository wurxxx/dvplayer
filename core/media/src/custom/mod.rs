//! 自定义媒体源：消费 DVPlayer 脚本、TVBox HTTP 配置、M3U/TXT 直播清单与封装导入包。
//!
//! 模块边界刻意拆开：
//! - `crypto`：DVENC 容器与 DVPlayer 宿主密码学原语；
//! - `net`：受限 HTTP（协议/地址/重定向/字节上限）；
//! - `dom`：不执行网页脚本的 HTML 解析与选择器（嵌入 JS 前导）；
//! - `format`：字节识别、分型、预览与暂存；
//! - `js`：QuickJS 受限运行时与统一宿主契约；
//! - `dvplayer`：把源输出映射为核心模型；
//! - `tvbox`：TVBox 配置解析与普通 HTTP JSON/XML 源；
//! - `source`：`MediaSource` 实现与实例生命周期；
//! - `api`：FFI / JNI 使用的导入、更新、取消入口。

pub mod api;
pub mod codec;
pub mod crypto;
pub mod dom;
pub mod dvplayer;
pub mod format;
pub mod js;
pub mod net;
pub mod protocol;
pub mod session;
pub mod source;
pub mod store;
pub mod tvbox;

#[cfg(test)]
mod tests;

pub use source::CustomSource;
