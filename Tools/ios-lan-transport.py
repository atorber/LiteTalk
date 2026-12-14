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
                elif dest == tree / "src/lib.rs":
                    dest.write_text(item.read_text() + "\npub use lan_login::IOS_LOGIN_PAIR;\n")
                else:
                    dest.symlink_to(item)
        args[index] = str(tree / "src/lib.rs")
        sys.exit(subprocess.call(args))
