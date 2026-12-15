#!/usr/bin/env python3
"""Compile the pinned protocol with a scoped iOS listener; never edit Cargo's checkout."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def scoped(source):
    def replace(old, new):
        nonlocal source
        if source.count(old) != 1:
            raise SystemExit("error: upstream LAN login changed; review the iOS listener scope")
        source = source.replace(old, new)

    start = source.index("        let addresses = wechat_platform::local_ipv4_addresses()")
    end = source.index("\n    }", start)
    replace(source[start:end], """        let (local, scanner) = IOS_LOGIN_PAIR.try_with(|pair| *pair)
            .map_err(|_| failure("missing_scope"))?;
        if !wechat_platform::current_wifi_pair(local, scanner) {
            return Err(failure("network_changed"));
        }
        Self::from_listener(bind_ports(local, 8050..=8100)?, vec![local], scanner, scope)""")
    replace("addresses: Vec<Ipv4Addr>,\n        scope: Scope,", "addresses: Vec<Ipv4Addr>,\n        scanner: Ipv4Addr,\n        scope: Scope,")
    replace("fn bind_ports(ports:", "fn bind_ports(local: Ipv4Addr, ports:")
    replace("TcpListener::bind((Ipv4Addr::UNSPECIFIED, port))", "TcpListener::bind((local, port))")
    replace("let port = listener.local_addr()?.port();", """let port = listener.local_addr()?.port();
        let local = addresses[0];""")
    replace("Ok((mut stream, _peer)) => {", """Ok((mut stream, peer)) if peer.ip() == scanner => {
                            if !wechat_platform::current_wifi_pair(local, scanner) { break; }""")
    replace("Err(error) if error.kind() == io::ErrorKind::WouldBlock => {}", """Ok(_) => (),
                        Err(error) if error.kind() == io::ErrorKind::WouldBlock => {}""")
    return source + "\ntokio::task_local! { pub static IOS_LOGIN_PAIR: (Ipv4Addr, Ipv4Addr); }\n"


def patch_push(source):
    def replace(old, new):
        nonlocal source
        if source.count(old) != 1:
            raise SystemExit("error: upstream push.rs changed; review typing push patch")
        source = source.replace(old, new)

    replace(
        "    pub fn is_typing_ticket_notice(&self) -> bool {\n        self.command == TYPING_TICKET_NOTICE\n    }",
        "    pub fn is_typing_ticket_notice(&self) -> bool {\n        self.command == TYPING_TICKET_NOTICE\n    }\n    pub fn is_typing_push_notice(&self) -> bool {\n        self.command == crate::typing::RECEIVE_COMMAND\n    }",
    )
    replace(
        "#[derive(Default)]\nstruct Inbox {\n    pending: VecDeque<Notification>,\n    noop_sent_ms: Option<u64>,\n}",
        "#[derive(Default)]\nstruct Inbox {\n    pending: VecDeque<Notification>,\n    typing_payloads: VecDeque<Vec<u8>>,\n    noop_sent_ms: Option<u64>,\n}",
    )
    replace(
        "        if packet.command == NOOP + REPLY_OFFSET && packet.sequence == NOOP_SEQUENCE {\n"
        "            ensure!(packet.payload.is_empty(), \"Invalid keepalive reply\");\n"
        "            self.noop_sent_ms = None;\n"
        "        } else {\n"
        "            for next in notifications(packet)? {",
        "        if packet.command == NOOP + REPLY_OFFSET && packet.sequence == NOOP_SEQUENCE {\n"
        "            ensure!(packet.payload.is_empty(), \"Invalid keepalive reply\");\n"
        "            self.noop_sent_ms = None;\n"
        "        } else if packet.sequence == 0 && packet.command == crate::typing::RECEIVE_COMMAND {\n"
        "            if packet.payload.len() <= 4096 {\n"
        "                if self.typing_payloads.len() >= 32 {\n"
        "                    self.typing_payloads.pop_front();\n"
        "                }\n"
        "                self.typing_payloads.push_back(packet.payload.clone());\n"
        "                if !self.pending.iter().any(|prior| prior.command == crate::typing::RECEIVE_COMMAND) {\n"
        "                    self.pending.push_back(Notification {\n"
        "                        command: crate::typing::RECEIVE_COMMAND,\n"
        "                        selector: 0,\n"
        "                    });\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            for next in notifications(packet)? {",
    )
    replace(
        "    pub(crate) async fn close(self) -> Result<()> {",
        "    pub(crate) fn take_typing_payloads(&mut self) -> Vec<Vec<u8>> {\n"
        "        self.inbox.typing_payloads.drain(..).collect()\n"
        "    }\n"
        "    pub(crate) async fn close(self) -> Result<()> {",
    )
    return source


def patch_account_push(source):
    def replace(old, new):
        nonlocal source
        if source.count(old) != 1:
            raise SystemExit("error: upstream account_push.rs changed; review typing push patch")
        source = source.replace(old, new)

    replace(
        "    pub async fn send_typing(",
        "    pub fn take_typing_pushes(&mut self) -> Vec<crate::typing::TypingStatusPush> {\n"
        "        let Ok((_, state)) = begin_push_request(&self.client, self.credential_generation) else {\n"
        "            return Vec::new();\n"
        "        };\n"
        "        self.connection\n"
        "            .take_typing_payloads()\n"
        "            .into_iter()\n"
        "            .filter_map(|raw| crate::typing::decode_typing_push(&state, &raw).ok())\n"
        "            .collect()\n"
        "    }\n"
        "    pub async fn send_typing(",
    )
    return source


if __name__ == "__main__":
    args = sys.argv[1:]
    if "--crate-name" not in args or args[args.index("--crate-name")+1] != "wechat_protocol":
        os.execvp(args[0], args)
    index = next(i for i, arg in enumerate(args) if arg.endswith("src/lib.rs"))
    root = Path(args[index]).resolve().parent.parent
    with tempfile.TemporaryDirectory() as temp:
        tree = Path(temp)
        for folder in (".", "src"):
            for item in (root / folder).iterdir():
                dest = tree / folder / item.name
                if dest == tree / "src":
                    dest.mkdir()
                elif dest == tree / "src/lan_login.rs":
                    dest.write_text(scoped(item.read_text()))
                elif dest == tree / "src/push.rs":
                    dest.write_text(patch_push(item.read_text()))
                elif dest == tree / "src/account_push.rs":
                    dest.write_text(patch_account_push(item.read_text()))
                elif dest == tree / "src/lib.rs":
                    dest.write_text(item.read_text() + "\npub use lan_login::IOS_LOGIN_PAIR;\n")
                else:
                    dest.symlink_to(item)
        args[index] = str(tree / "src/lib.rs")
        sys.exit(subprocess.call(args))
