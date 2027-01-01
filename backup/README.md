# 签名密钥加密备份

本目录保存 LDLProxy / 老戴理 的发布签名材料加密归档，用于发布机或本地密钥丢失后恢复更新能力。

## 文件

- `ldl-release-signing-20270102.tar.gz.gpg` — GPG 对称加密（AES-256）的 tar.gz，内含：
  - `ldl-release.keystore`（PKCS12，别名 `androiddebugkey`）
  - `ldl-release.credentials`（keystore / key 口令）
  - `local.properties.build`（原发布机构建配置）
  - `local.properties.构建签名配置`（配置模板）
  - `README.txt`（恢复说明与证书指纹）

证书 SHA-256：`5D:D4:98:49:8F:D6:F2:3D:B8:BC:B2:A3:B9:30:10:B7:1E:A3:EF:72:C9:05:DC:D8:A5:6C:13:72:7E:55:1C:56`

## 解密

解密口令由项目维护者单独保管，**不写入本仓库**。在有 GnuPG 的机器上执行：

```bash
gpg --batch --yes --pinentry-mode loopback --passphrase-fd 0 \
    --output ldl-release-signing-20270102.tar.gz \
    --decrypt backup/ldl-release-signing-20270102.tar.gz.gpg
# 按提示从 stdin 输入备份口令
tar xzf ldl-release-signing-20270102.tar.gz -C <目标目录>
```

> 注意：本仓库为公开仓库。加密归档只是防止误删/单机故障，不能替代离线安全保管；请使用高强度的独立备份口令，并妥善保护解密口令。
