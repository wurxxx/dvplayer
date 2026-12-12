import SwiftUI
import DvCore

/// 115 / 夸克登录区。
///
/// 扫码、状态轮询与 Cookie 兑换都在共享核心；这里只画二维码、切 115 登录端、
/// 粘贴 Cookie。登录成功后把不透明凭据交给父表单，由 AppState 写 Keychain。
struct CloudLoginPanel: View {
    let kind: String
    let proxy: String
    @Binding var credential: String
    @Binding var account: String

    @State private var app = "alipaymini"
    @State private var apps: [CloudLoginApp] = []
    @State private var session: String?
    @State private var qr: CloudQr?
    @State private var hint = ""
    @State private var status: String?
    @State private var statusIsError = false
    @State private var busy = false
    @State private var showCookie = false
    @State private var cookieText = ""
    @State private var pollTask: Task<Void, Never>?

    private var isP115: Bool { kind.lowercased() == "p115" }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            VStack(alignment: .leading, spacing: 2) {
                Text(isP115 ? "115 账号" : "夸克账号")
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.text)
                Text(subtitle)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }

            if isP115 && !apps.isEmpty {
                FieldLabel(text: "扫码端")
                FlowLayout(spacing: 6) {
                    ForEach(apps) { item in
                        Button {
                            guard app != item.id else { return }
                            app = item.id
                            begin()
                        } label: {
                            Text(item.label.replacingOccurrences(of: "（推荐）", with: ""))
                                .font(.system(size: 11.5))
                                .foregroundStyle(app == item.id ? Theme.accentInk : Theme.muted)
                                .padding(.horizontal, 9)
                                .padding(.vertical, 5)
                                .background(app == item.id ? Theme.accentSoft : Theme.surface,
                                            in: RoundedRectangle(cornerRadius: 7))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 7)
                                        .stroke(app == item.id ? Theme.accent.opacity(0.5) : Theme.hairline,
                                                lineWidth: 1)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            if let qr {
                HStack {
                    Spacer(minLength: 0)
                    QrCanvas(qr: qr)
                        .frame(width: 188, height: 188)
                        .padding(10)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 10))
                    Spacer(minLength: 0)
                }
            }

            if !hint.isEmpty, qr != nil {
                Text(hint)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }

            HStack(spacing: 8) {
                if session != nil {
                    Button("取消登录") {
                        endSession()
                        qr = nil
                        status = "已取消登录"
                        statusIsError = false
                    }
                    .buttonStyle(SecondaryButtonStyle())
                }
                if !credential.isEmpty {
                    Button("重新登录") {
                        credential = ""
                        account = ""
                        begin()
                    }
                    .buttonStyle(SecondaryButtonStyle())
                }
                // 终态（过期 / 取消 / 失败）或启动失败之后 session、qr、凭据全空，
                // 取消 / 重登按钮都藏着；没有这个按钮，用户只能关表单重开。
                if session == nil, qr == nil, credential.isEmpty, !busy {
                    Button("重新获取二维码") {
                        begin()
                    }
                    .buttonStyle(SecondaryButtonStyle())
                }
                Button(showCookie ? "收起 Cookie" : "粘贴 Cookie") {
                    showCookie.toggle()
                }
                .buttonStyle(SecondaryButtonStyle())
            }

            if let status {
                Text(status)
                    .font(.system(size: 11.5))
                    .foregroundStyle(statusIsError ? Theme.danger : Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }

            if showCookie {
                // Cookie 是凭据：SecureField 掩码（macOS 没有多行密文输入，
                // 单行密文框与应用里密码框同一套做法）；登录成功后清空。
                SecureField(
                    isP115 ? "粘贴包含 UID/CID/SEID 的整段 Cookie" : "粘贴包含 __puus 的整段 Cookie",
                    text: $cookieText
                )
                .font(.system(size: 12, design: .monospaced))
                .textFieldStyle(.plain)
                .foregroundStyle(Theme.text)
                // 20 + 上下内边距 7×2 = 34，与表单输入框紧凑档同高（item 274）。
                .frame(height: 20)
                .padding(.horizontal, 10)
                .padding(.vertical, 7)
                .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 8))
                .overlay(
                    RoundedRectangle(cornerRadius: 8).stroke(Theme.hairline, lineWidth: 1)
                )
                Button(busy ? "验证中…" : "用 Cookie 登录") {
                    begin(cookie: cookieText.trimmingCharacters(in: .whitespacesAndNewlines))
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(busy || cookieText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .onAppear {
            if credential.isEmpty { begin() }
        }
        .onDisappear { endSession() }
    }

    private var subtitle: String {
        if !credential.isEmpty {
            return account.isEmpty ? "已登录" : "已登录：\(account)"
        }
        return isP115
            ? "用 115 App 扫码；默认支付宝小程序，不影响网页端"
            : "用夸克 App 扫码，或粘贴 Cookie"
    }

    private func endSession() {
        pollTask?.cancel()
        pollTask = nil
        if let session {
            CloudLogin.cancel(session: session)
        }
        session = nil
        // 会话结束就把二维码一并清掉：终态 / 取消 / 重开都走这里，
        // 否则界面上会留一张已经过期的码误导用户继续扫。
        qr = nil
        hint = ""
    }

    private func begin(cookie: String = "") {
        guard !busy else { return }
        endSession()
        busy = true
        status = nil
        statusIsError = false
        let kind = self.kind
        let app = self.app
        let proxy = self.proxy
        Task {
            let result: Result<CloudLoginStart, Error>
            do {
                result = .success(try await Task.detached(priority: .userInitiated) {
                    try CloudLogin.start(kind: kind, app: app, cookie: cookie, proxy: proxy)
                }.value)
            } catch {
                result = .failure(error)
            }
            await MainActor.run {
                busy = false
                switch result {
                case .success(let start):
                    apps = start.apps
                    if let app = start.app, !app.isEmpty { self.app = app }
                    if start.isAuthorized {
                        accept(start.credential, account: start.account)
                    } else {
                        session = start.session
                        qr = start.qr
                        hint = start.hint
                        poll(session: start.session, delayMs: max(start.pollAfterMs, 1000))
                    }
                case .failure(let error):
                    status = "无法开始登录：\(error.localizedDescription)"
                    statusIsError = true
                }
            }
        }
    }

    private func accept(_ token: String?, account: CloudAccount?) {
        guard let token, !token.isEmpty else {
            session = nil
            status = "核心没有返回登录凭据"
            statusIsError = true
            return
        }
        credential = token
        if let account {
            let display = account.userName.isEmpty ? account.userId : account.userName
            if !display.isEmpty { self.account = display }
        }
        // 登录成功：粘贴框里的 Cookie 是凭据，立刻从输入框清掉。
        cookieText = ""
        session = nil
        qr = nil
        pollTask?.cancel()
        pollTask = nil
        status = self.account.isEmpty ? "已登录" : "已登录：\(self.account)"
        statusIsError = false
    }

    private func poll(session: String, delayMs: Int) {
        pollTask?.cancel()
        pollTask = Task { @MainActor in
            var delay = max(delayMs, 1000)
            while !Task.isCancelled, self.session == session {
                try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000)
                if Task.isCancelled || self.session != session { return }

                let poll: CloudLoginPoll
                do {
                    poll = try await Task.detached(priority: .userInitiated) {
                        try CloudLogin.poll(session: session)
                    }.value
                    // await 期间用户可能已取消 / 重开会话：回包属于旧会话就丢弃，
                    // 否则取消后还会被旧结果盖成「已登录」。
                    guard self.session == session else { return }
                } catch {
                    guard self.session == session else { return }
                    let text = error.localizedDescription
                    if text.contains("AUTH_EXPIRED") || text.contains("不存在") {
                        endSession()
                        status = text
                        statusIsError = true
                        return
                    }
                    status = "网络暂时不可用，正在重试…"
                    statusIsError = false
                    delay = min(max(delay * 2, 1500), 5000)
                    continue
                }

                if poll.isAuthorized {
                    accept(poll.credential, account: poll.account)
                    return
                }
                if poll.isTerminal {
                    endSession()
                    status = poll.message.isEmpty ? "登录会话已结束" : poll.message
                    statusIsError = true
                    return
                }
                status = poll.message.isEmpty ? nil : poll.message
                statusIsError = false
                delay = min(max(poll.pollAfterMs, 800), 30_000)
            }
        }
    }
}

private struct QrCanvas: View {
    let qr: CloudQr

    var body: some View {
        Canvas { context, size in
            let modules = max(qr.size, 1)
            let cell = min(size.width, size.height) / CGFloat(modules)
            let left = (size.width - cell * CGFloat(modules)) / 2
            let top = (size.height - cell * CGFloat(modules)) / 2
            for (y, row) in qr.rows.enumerated() {
                for (x, bit) in row.enumerated() where bit == "1" {
                    let rect = CGRect(
                        x: left + CGFloat(x) * cell,
                        y: top + CGFloat(y) * cell,
                        width: cell + 0.35,
                        height: cell + 0.35
                    )
                    context.fill(Path(rect), with: .color(.black))
                }
            }
        }
    }
}
