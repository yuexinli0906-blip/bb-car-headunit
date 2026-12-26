#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
apk-resign.py  —  用车机认可的 Freescale 平台证书重签名 APK

纯 Python 标准库实现，不依赖 Java / Android SDK / openssl / apksigner。
只做本地文件处理：不联网、不执行 APK、不刷写任何设备。

子命令：
  inspect   查看 APK 的签名者证书指纹、SDK、ABI
  verify    校验 v1(JAR) 签名：清单摘要、SF 摘要、RSA 签名
  checkkey  检查一把私钥是否与平台证书匹配
  resign    用平台证书 + 私钥重签名 APK
  selftest  用临时生成的测试密钥走完整签名流程，验证工具自身正确

私钥格式：PKCS#8 PEM/DER(.pk8)、PKCS#1 PEM/DER。
文件名全程按原始字节处理，避免中文或非 UTF-8 条目名被破坏。
"""
import argparse
import base64
import hashlib
import os
import struct
import sys
import zlib

# ----------------------------------------------------------------------------
# DER
# ----------------------------------------------------------------------------

def der_read(data, off):
    start = off
    tag = data[off]
    ln = data[off + 1]
    p = off + 2
    if ln & 0x80:
        n = ln & 0x7F
        ln = int.from_bytes(data[p:p + n], 'big')
        p += n
    return tag, start, p, ln, p + ln


def der_children(data, off, ln):
    out = []
    end = off + ln
    while off < end:
        tag, start, vo, vl, nxt = der_read(data, off)
        out.append((tag, start, vo, vl, nxt))
        off = nxt
    return out


def der_len(n):
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, 'big')
    return bytes([0x80 | len(b)]) + b


def der_tlv(tag, value):
    return bytes([tag]) + der_len(len(value)) + value


def der_int(i):
    if i == 0:
        return der_tlv(0x02, b'\x00')
    return der_tlv(0x02, i.to_bytes((i.bit_length() + 8) // 8, 'big'))


def der_oid(oid):
    parts = [int(x) for x in oid.split('.')]
    out = bytearray([parts[0] * 40 + parts[1]])
    for p in parts[2:]:
        chunks = []
        v = p
        chunks.append(v & 0x7F)
        v >>= 7
        while v:
            chunks.append((v & 0x7F) | 0x80)
            v >>= 7
        out += bytes(reversed(chunks))
    return der_tlv(0x06, bytes(out))


def oid_to_str(b):
    if not b:
        return ''
    out = [str(b[0] // 40), str(b[0] % 40)]
    v = 0
    for c in b[1:]:
        v = (v << 7) | (c & 0x7F)
        if not (c & 0x80):
            out.append(str(v))
            v = 0
    return '.'.join(out)


OID_SHA1 = '1.3.14.3.2.26'
OID_SHA256 = '2.16.840.1.101.3.4.2.1'
OID_RSA = '1.2.840.113549.1.1.1'
OID_PKCS7_DATA = '1.2.840.113549.1.7.1'
OID_PKCS7_SIGNED = '1.2.840.113549.1.7.2'

HASH_BY_OID = {OID_SHA1: 'sha1', OID_SHA256: 'sha256'}
OID_BY_HASH = {'sha1': OID_SHA1, 'sha256': OID_SHA256}
# 清单/SF 里的属性名 -> 摘要算法
ATTR_HASH = {b'SHA1-Digest': 'sha1', b'SHA-256-Digest': 'sha256',
             b'SHA1-Digest-Manifest': 'sha1', b'SHA-256-Digest-Manifest': 'sha256'}


def alg_id(oid):
    return der_tlv(0x30, der_oid(oid) + der_tlv(0x05, b''))


ALG_SHA1 = alg_id(OID_SHA1)
ALG_RSA = der_tlv(0x30, der_oid(OID_RSA) + der_tlv(0x05, b''))

# ----------------------------------------------------------------------------
# RSA
# ----------------------------------------------------------------------------

class RSAPrivateKey(object):
    def __init__(self, n, e, d, p=None, q=None, dp=None, dq=None, qinv=None):
        self.n, self.e, self.d = n, e, d
        self.p, self.q, self.dp, self.dq, self.qinv = p, q, dp, dq, qinv

    @property
    def size(self):
        return (self.n.bit_length() + 7) // 8

    def sign_raw(self, m):
        if self.p and self.q and self.dp and self.dq and self.qinv:
            m1 = pow(m, self.dp, self.p)
            m2 = pow(m, self.dq, self.q)
            h = (self.qinv * (m1 - m2)) % self.p
            return (m2 + h * self.q) % self.n
        return pow(m, self.d, self.n)


class RSAPublicKey(object):
    def __init__(self, n, e):
        self.n, self.e = n, e

    @property
    def size(self):
        return (self.n.bit_length() + 7) // 8


def digestinfo(oid, digest):
    return der_tlv(0x30,
                   der_tlv(0x30, der_oid(oid) + der_tlv(0x05, b'')) +
                   der_tlv(0x04, digest))


def pkcs1_v15_encode(oid, digest, k):
    di = digestinfo(oid, digest)
    if k < len(di) + 11:
        raise ValueError('密钥长度不足以容纳 DigestInfo')
    return b'\x00\x01' + b'\xff' * (k - len(di) - 3) + b'\x00' + di


def rsa_sign(priv, data, alg='sha1'):
    oid = OID_BY_HASH[alg]
    em = pkcs1_v15_encode(oid, hashlib.new(alg, data).digest(), priv.size)
    return priv.sign_raw(int.from_bytes(em, 'big')).to_bytes(priv.size, 'big')


def rsa_verify(pub, data, sig, alg='sha1'):
    try:
        if len(sig) != pub.size:
            return False
        oid = OID_BY_HASH[alg]
        em = pow(int.from_bytes(sig, 'big'), pub.e, pub.n).to_bytes(pub.size, 'big')
        return em == pkcs1_v15_encode(oid, hashlib.new(alg, data).digest(), pub.size)
    except Exception:
        return False


# ----------------------------------------------------------------------------
# 密钥 / 证书
# ----------------------------------------------------------------------------

def _int_at(data, item):
    return int.from_bytes(data[item[2]:item[2] + item[3]], 'big')


def parse_pkcs1(data):
    tag, start, vo, vl, nxt = der_read(data, 0)
    if tag != 0x30:
        raise ValueError('不是 PKCS#1 RSAPrivateKey')
    vals = [_int_at(data, it) for it in der_children(data, vo, vl)]
    if len(vals) < 9:
        raise ValueError('PKCS#1 字段不足：%d' % len(vals))
    return RSAPrivateKey(vals[1], vals[2], vals[3], vals[4], vals[5], vals[6], vals[7], vals[8])


def parse_private_key(blob):
    data = blob
    if b'-----BEGIN' in data:
        b64, on = [], False
        for l in data.decode('ascii', 'ignore').splitlines():
            l = l.strip()
            if l.startswith('-----BEGIN'):
                on = True
                continue
            if l.startswith('-----END'):
                break
            if on:
                b64.append(l)
        data = base64.b64decode(''.join(b64))
    tag, start, vo, vl, nxt = der_read(data, 0)
    if tag != 0x30:
        raise ValueError('私钥不是 DER SEQUENCE')
    items = der_children(data, vo, vl)
    if len(items) == 3 and items[1][0] == 0x30 and items[2][0] == 0x04:
        alg = der_children(data, items[1][2], items[1][3])
        if alg and alg[0][0] == 0x06:
            oid = oid_to_str(data[alg[0][2]:alg[0][2] + alg[0][3]])
            if oid != OID_RSA:
                raise ValueError('仅支持 RSA 私钥，遇到 OID %s' % oid)
        return parse_pkcs1(data[items[2][2]:items[2][2] + items[2][3]])
    return parse_pkcs1(data)


def parse_cert(data):
    info = {'der': data,
            'sha1': hashlib.sha1(data).hexdigest().upper(),
            'sha256': hashlib.sha256(data).hexdigest().upper()}
    tag, start, vo, vl, nxt = der_read(data, 0)
    if tag != 0x30:
        raise ValueError('证书不是 SEQUENCE')
    top = der_children(data, vo, vl)
    inner = der_children(data, top[0][2], top[0][3])
    idx = 1 if inner and inner[0][0] == 0xA0 else 0
    info['serial_raw'] = data[inner[idx][1]:inner[idx][4]]
    idx += 1
    info['sigalg_raw'] = data[inner[idx][1]:inner[idx][4]]
    idx += 1
    info['issuer_raw'] = data[inner[idx][1]:inner[idx][4]]
    idx += 1
    info['validity_raw'] = data[inner[idx][1]:inner[idx][4]]
    idx += 1
    info['subject_raw'] = data[inner[idx][1]:inner[idx][4]]
    idx += 1
    spki = inner[idx]
    info['spki_raw'] = data[spki[1]:spki[4]]
    spki_kids = der_children(data, spki[2], spki[3])
    bs = data[spki_kids[1][2]:spki_kids[1][2] + spki_kids[1][3]]
    if bs[0] != 0:
        raise ValueError('SPKI BIT STRING 未使用位数不为 0')
    seq = der_read(bs, 1)
    pub = der_children(bs, seq[2], seq[3])
    if len(pub) < 2:
        raise ValueError('RSAPublicKey 字段不足')
    info['pubkey'] = RSAPublicKey(
        int.from_bytes(bs[pub[0][2]:pub[0][2] + pub[0][3]], 'big'),
        int.from_bytes(bs[pub[1][2]:pub[1][2] + pub[1][3]], 'big'))
    return info


def parse_signer_info(data, item):
    if item[0] != 0x30:
        return None
    kids = der_children(data, item[2], item[3])
    if len(kids) < 5:
        return None
    if kids[0][0] != 0x02 or kids[1][0] != 0x30 or kids[-1][0] != 0x04:
        return None
    ias = der_children(data, kids[1][2], kids[1][3])
    if len(ias) != 2 or ias[0][0] != 0x30 or ias[1][0] != 0x02:
        return None
    idx = 2
    signed_attrs = None
    if kids[idx][0] == 0xA0:
        a = kids[idx]
        signed_attrs = der_tlv(0x31, data[a[2]:a[2] + a[3]])
        idx += 1
    if idx + 1 >= len(kids):
        return None
    if kids[idx][0] != 0x30 or kids[idx + 1][0] != 0x30:
        return None
    dalg = der_children(data, kids[idx][2], kids[idx][3])
    digest_oid = ''
    if dalg and dalg[0][0] == 0x06:
        digest_oid = oid_to_str(data[dalg[0][2]:dalg[0][2] + dalg[0][3]])
    return {'issuer_raw': data[ias[0][1]:ias[0][4]],
            'serial_raw': data[ias[1][1]:ias[1][4]],
            'digest_oid': digest_oid,
            'sig': data[kids[-1][2]:kids[-1][2] + kids[-1][3]],
            'signed_attrs': signed_attrs}


def parse_pkcs7(data):
    tag, start, vo, vl, nxt = der_read(data, 0)
    top = der_children(data, vo, vl)
    if not top or top[0][0] != 0x06:
        raise ValueError('不是 PKCS#7')
    if oid_to_str(data[top[0][2]:top[0][2] + top[0][3]]) != OID_PKCS7_SIGNED:
        raise ValueError('不是 PKCS#7 SignedData')
    sd = der_children(data, top[1][2], top[1][3])
    sd_items = der_children(data, sd[0][2], sd[0][3])
    certs, signer = [], None
    for it in sd_items:
        if it[0] == 0xA0:
            for c in der_children(data, it[2], it[3]):
                if c[0] == 0x30:
                    certs.append(parse_cert(data[c[1]:c[4]]))
        elif it[0] == 0x31:
            for s in der_children(data, it[2], it[3]):
                si = parse_signer_info(data, s)
                if si is not None:
                    signer = si
    return certs, signer


# ----------------------------------------------------------------------------
# ZIP（原始字节层）
# ----------------------------------------------------------------------------

class ZipEntry(object):
    __slots__ = ('name', 'flag', 'method', 'mtime', 'mdate', 'crc', 'csize', 'usize',
                 'ext_attr', 'int_attr', 'ver_made', 'ver_need', 'extra', 'comment',
                 'data', 'raw')

    def __init__(self):
        self.name = b''
        self.flag = 0
        self.method = 0
        self.mtime = 0
        self.mdate = 0
        self.crc = 0
        self.csize = 0
        self.usize = 0
        self.ext_attr = 0
        self.int_attr = 0
        self.ver_made = 20
        self.ver_need = 20
        self.extra = b''
        self.comment = b''
        self.data = b''
        self.raw = b''


def read_zip(path):
    with open(path, 'rb') as f:
        buf = f.read()
    eocd = buf.rfind(b'PK\x05\x06')
    if eocd < 0:
        raise ValueError('找不到 ZIP 结束标记')
    (disk, cd_disk, n_this, n_total, cd_size, cd_off, clen) = struct.unpack_from('<HHHHIIH', buf, eocd + 4)
    if cd_off == 0xFFFFFFFF or n_total == 0xFFFF:
        raise ValueError('暂不支持 ZIP64')
    entries = []
    p = cd_off
    for _ in range(n_total):
        if buf[p:p + 4] != b'PK\x01\x02':
            raise ValueError('中央目录损坏')
        (ver_made, ver_need, flag, method, mtime, mdate, crc, csize, usize,
         nlen, elen, clen2, disk_start, int_attr, ext_attr, lho) = struct.unpack_from('<HHHHHHIIIHHHHHII', buf, p + 4)
        name = buf[p + 46:p + 46 + nlen]
        extra = buf[p + 46 + nlen:p + 46 + nlen + elen]
        comment = buf[p + 46 + nlen + elen:p + 46 + nlen + elen + clen2]
        e = ZipEntry()
        e.name, e.flag, e.method = name, flag, method
        e.mtime, e.mdate, e.crc = mtime, mdate, crc
        e.csize, e.usize = csize, usize
        e.int_attr, e.ext_attr = int_attr, ext_attr
        e.ver_made, e.ver_need = ver_made, ver_need
        e.extra, e.comment = extra, comment
        # 读本地头定位数据
        if buf[lho:lho + 4] != b'PK\x03\x04':
            raise ValueError('本地文件头损坏: %r' % name)
        ln, le = struct.unpack_from('<HH', buf, lho + 26)
        dstart = lho + 30 + ln + le
        cdata = buf[dstart:dstart + csize]
        if method == 0:
            e.data = cdata
        elif method == 8:
            e.data = zlib.decompress(cdata, -15)
        else:
            raise ValueError('不支持的压缩方式 %d (%r)' % (method, name))
        e.raw = cdata
        entries.append(e)
        p += 46 + nlen + elen + clen2
    return entries


def write_zip(path, entries, tail_files):
    """entries: 保留的原始条目；tail_files: [(name_bytes, data_bytes)] 追加在末尾"""
    out = bytearray()
    central = bytearray()
    for e in list(entries) + [_mk_entry(n, d) for n, d in tail_files]:
        if e.method == 8:
            co = zlib.compressobj(9, zlib.DEFLATED, -15)
            cdata = co.compress(e.data) + co.flush()
        else:
            cdata = e.data
        crc = zlib.crc32(e.data) & 0xFFFFFFFF
        lho = len(out)
        out += struct.pack('<IHHHHHIIIHH', 0x04034b50, e.ver_need, e.flag, e.method,
                           e.mtime, e.mdate, crc, len(cdata), len(e.data),
                           len(e.name), 0)
        out += e.name
        out += cdata
        central += struct.pack('<IHHHHHHIIIHHHHHII', 0x02014b50, e.ver_made, e.ver_need,
                               e.flag, e.method, e.mtime, e.mdate, crc,
                               len(cdata), len(e.data), len(e.name), 0, 0,
                               0, e.int_attr, e.ext_attr, lho)
        central += e.name
    cd_off = len(out)
    out += central
    out += struct.pack('<IHHHHIIH', 0x06054b50, 0, 0, len(entries) + len(tail_files),
                       len(entries) + len(tail_files), len(central), cd_off, 0)
    with open(path, 'wb') as f:
        f.write(bytes(out))


def _mk_entry(name, data):
    e = ZipEntry()
    e.name = name
    e.flag = 0
    e.method = 8
    e.mtime, e.mdate = 0, 0x21
    e.ver_made = 20
    e.ver_need = 20
    e.data = data
    e.int_attr = 0
    e.ext_attr = 0
    return e


def is_signature_name(name):
    up = name.upper()
    if not up.startswith(b'META-INF/'):
        return False
    base = up[len(b'META-INF/'):]
    if b'/' in base:
        return False
    return base == b'MANIFEST.MF' or base.endswith((b'.SF', b'.RSA', b'.DSA', b'.EC'))


def signable(entries):
    return [e for e in entries if not e.name.endswith(b'/') and not is_signature_name(e.name)]


# ----------------------------------------------------------------------------
# JAR 清单（字节）
# ----------------------------------------------------------------------------

def manifest_wrap(line):
    if len(line) <= 72:
        return line
    out = [line[:72]]
    rest = line[72:]
    while rest:
        out.append(b' ' + rest[:71])
        rest = rest[71:]
    return b'\r\n'.join(out)


DIGEST_ATTR = {'sha1': b'SHA1-Digest', 'sha256': b'SHA-256-Digest'}
MANIFEST_ATTR = {'sha1': b'SHA1-Digest-Manifest', 'sha256': b'SHA-256-Digest-Manifest'}


def build_manifest(items, alg='sha1'):
    attr = DIGEST_ATTR[alg]
    parts = [manifest_wrap(b'Manifest-Version: 1.0') + b'\r\n',
             manifest_wrap(b'Created-By: 1.0 (Android)') + b'\r\n',
             b'\r\n']
    for name, digest in items:
        parts.append(manifest_wrap(b'Name: ' + name) + b'\r\n')
        parts.append(manifest_wrap(attr + b': ' + digest) + b'\r\n')
        parts.append(b'\r\n')
    return b''.join(parts)


def split_blocks(raw):
    blocks = []
    pos = 0
    while pos < len(raw):
        idx = raw.find(b'\r\n\r\n', pos)
        if idx < 0:
            blocks.append((pos, len(raw)))
            break
        blocks.append((pos, idx + 4))
        pos = idx + 4
    return blocks


def parse_attrs(block):
    attrs = {}
    cur = None
    for line in block.split(b'\r\n'):
        if not line:
            continue
        if line.startswith(b' ') and cur is not None:
            attrs[cur] += line[1:]
            continue
        if b':' in line:
            k, v = line.split(b':', 1)
            cur = k.strip()
            attrs[cur] = v.strip()
    return attrs


def build_sf(manifest_bytes, sections, alg='sha1'):
    attr = DIGEST_ATTR[alg]
    mattr = MANIFEST_ATTR[alg]
    parts = [manifest_wrap(b'Signature-Version: 1.0') + b'\r\n',
             manifest_wrap(b'Created-By: 1.0 (Android)') + b'\r\n',
             manifest_wrap(mattr + b': ' +
                           base64.b64encode(hashlib.new(alg, manifest_bytes).digest())) + b'\r\n',
             b'\r\n']
    for name, block in sections:
        parts.append(manifest_wrap(b'Name: ' + name) + b'\r\n')
        parts.append(manifest_wrap(attr + b': ' +
                                   base64.b64encode(hashlib.new(alg, block).digest())) + b'\r\n')
        parts.append(b'\r\n')
    return b''.join(parts)


def build_pkcs7(cert_info, signature, alg='sha1'):
    signer_info = der_tlv(0x30,
                          der_int(1) +
                          der_tlv(0x30, cert_info['issuer_raw'] + cert_info['serial_raw']) +
                          alg_id(OID_BY_HASH[alg]) + ALG_RSA + der_tlv(0x04, signature))
    signed_data = der_tlv(0x30,
                          der_int(1) +
                          der_tlv(0x31, alg_id(OID_BY_HASH[alg])) +
                          der_tlv(0x30, der_oid(OID_PKCS7_DATA)) +
                          der_tlv(0xA0, cert_info['der']) +
                          der_tlv(0x31, signer_info))
    return der_tlv(0x30, der_oid(OID_PKCS7_SIGNED) + der_tlv(0xA0, signed_data))


# ----------------------------------------------------------------------------
# 校验
# ----------------------------------------------------------------------------

def check_digest(attrs, data, manifest=False):
    """按属性名里声明的算法校验摘要；返回 (是否匹配, 属性名, 算法)"""
    for k, alg in ATTR_HASH.items():
        if k not in attrs:
            continue
        is_manifest_attr = k.endswith(b'-Manifest')
        if is_manifest_attr != manifest:
            continue
        got = base64.b64encode(hashlib.new(alg, data).digest())
        return attrs[k] == got, k, alg
    return None, None, None


def verify_apk(path):
    res = {'ok': False, 'errors': [], 'info': {}}
    entries = read_zip(path)
    by_name = {e.name: e for e in entries}
    mf_e = by_name.get(b'META-INF/MANIFEST.MF')
    sf_e = None
    rsa_e = None
    for e in entries:
        up = e.name.upper()
        if not up.startswith(b'META-INF/') or b'/' in up[len(b'META-INF/'):]:
            continue
        if up.endswith(b'.SF'):
            sf_e = e
        elif up.endswith((b'.RSA', b'.DSA', b'.EC')):
            rsa_e = e
    if not (mf_e and sf_e and rsa_e):
        res['errors'].append('缺少 v1 签名文件 (MANIFEST.MF / .SF / .RSA)')
        return res

    mf, sf = mf_e.data, sf_e.data
    mf_sections = {}
    for s, e in split_blocks(mf):
        a = parse_attrs(mf[s:e])
        if b'Name' in a:
            mf_sections[a[b'Name']] = mf[s:e]
    sf_main = {}
    sf_sections = {}
    for s, e in split_blocks(sf):
        a = parse_attrs(sf[s:e])
        if b'Name' in a:
            sf_sections[a[b'Name']] = a
        else:
            sf_main = a

    ok, attr, alg = check_digest(sf_main, mf, manifest=True)
    if ok is None:
        res['errors'].append('SF 主段没有可识别的摘要属性')
    elif not ok:
        res['errors'].append('%s 不匹配' % attr.decode())
    else:
        res['info']['digest_alg'] = alg

    for name, a in sf_sections.items():
        if name not in mf_sections:
            res['errors'].append('SF 段在清单中不存在: %r' % name)
            continue
        ok2, attr2, _ = check_digest(a, mf_sections[name])
        if ok2 is None:
            res['errors'].append('SF 段没有可识别的摘要属性: %r' % name)
        elif not ok2:
            res['errors'].append('SF 段摘要不匹配(%s): %r' % (attr2.decode(), name))

    checked = 0
    for e in signable(entries):
        if e.name not in mf_sections:
            res['errors'].append('清单缺少条目: %r' % e.name)
            continue
        a = parse_attrs(mf_sections[e.name])
        ok3, attr3, _ = check_digest(a, e.data)
        if ok3 is None:
            res['errors'].append('清单段没有可识别的摘要属性: %r' % e.name)
        elif not ok3:
            res['errors'].append('文件摘要不匹配(%s): %r' % (attr3.decode(), e.name))
        checked += 1

    try:
        certs, signer = parse_pkcs7(rsa_e.data)
        cert = certs[0]
        res['info']['signer_cert_sha1'] = cert['sha1']
        res['info']['signer_cert_sha256'] = cert['sha256']
        res['info']['key_bits'] = cert['pubkey'].n.bit_length()
        sig_alg = HASH_BY_OID.get(signer.get('digest_oid', ''), None)
        if sig_alg is None:
            res['errors'].append('不支持的签名摘要算法 OID=%s' % signer.get('digest_oid'))
        else:
            res['info']['sig_alg'] = sig_alg
            signed_input = signer['signed_attrs'] if signer.get('signed_attrs') else sf
            res['info']['signed_attrs'] = bool(signer.get('signed_attrs'))
            if rsa_verify(cert['pubkey'], signed_input, signer['sig'], sig_alg):
                res['info']['signature_ok'] = True
            else:
                res['errors'].append('CERT.SF 的 RSA 签名校验失败')
        if signer['serial_raw'] != cert['serial_raw'] or signer['issuer_raw'] != cert['issuer_raw']:
            res['errors'].append('SignerInfo 与证书不一致')
    except Exception as ex:
        res['errors'].append('解析 PKCS#7 失败: %s' % ex)

    res['info']['entries_checked'] = checked
    res['info']['manifest_entries'] = len(mf_sections)
    res['ok'] = not res['errors']
    return res


# ----------------------------------------------------------------------------
# 子命令
# ----------------------------------------------------------------------------

def load_cert(path):
    with open(path, 'rb') as f:
        blob = f.read()
    if b'-----BEGIN CERTIFICATE-----' in blob:
        b64, on = [], False
        for l in blob.decode('ascii', 'ignore').splitlines():
            l = l.strip()
            if l.startswith('-----BEGIN'):
                on = True
                continue
            if l.startswith('-----END'):
                break
            if on:
                b64.append(l)
        blob = base64.b64decode(''.join(b64))
    return parse_cert(blob)


def cmd_inspect(args):
    entries = read_zip(args.apk)
    names = [e.name for e in entries]
    print('文件      : %s' % args.apk)
    print('大小      : %d 字节' % os.path.getsize(args.apk))
    abis = sorted({n.split(b'/')[1].decode('ascii', 'replace')
                   for n in names if n.startswith(b'lib/') and n.count(b'/') >= 2})
    print('ABI       : %s' % (', '.join(abis) or '(无原生库)'))
    nonascii = [n for n in names if any(b > 127 for b in n)]
    print('非ASCII条目: %d 个' % len(nonascii))
    rsa = None
    for e in entries:
        up = e.name.upper()
        if up.startswith(b'META-INF/') and up.endswith((b'.RSA', b'.DSA', b'.EC')):
            rsa = e
            break
    if not rsa:
        print('签名      : 无 v1 签名')
        return 0
    certs, signer = parse_pkcs7(rsa.data)
    for i, c in enumerate(certs):
        print('签名证书%d : SHA1=%s' % (i, c['sha1']))
        print('            SHA256=%s' % c['sha256'])
        print('            公钥位数=%d' % c['pubkey'].n.bit_length())
    print('带签名属性: %s' % ('是' if signer and signer.get('signed_attrs') else '否'))
    return 0


def cmd_verify(args):
    r = verify_apk(args.apk)
    print('文件      : %s' % args.apk)
    print('校验条目  : %d' % r['info'].get('entries_checked', 0))
    if 'signer_cert_sha1' in r['info']:
        print('签名证书  : SHA1=%s' % r['info']['signer_cert_sha1'])
        print('            SHA256=%s' % r['info']['signer_cert_sha256'])
    print('RSA 签名  : %s' % ('通过' if r['info'].get('signature_ok') else '未通过'))
    if r['info'].get('sig_alg'):
        print('签名算法  : %s' % r['info']['sig_alg'])
    if r['info'].get('digest_alg'):
        print('清单算法  : %s' % r['info']['digest_alg'])
    if r['ok']:
        print('结果      : 签名完整有效')
    else:
        print('结果      : 存在问题（%d 项）' % len(r['errors']))
        for e in r['errors'][:12]:
            print('   - %s' % e)
    return 0 if r['ok'] else 1


def cmd_checkkey(args):
    cert = load_cert(args.cert)
    with open(args.key, 'rb') as f:
        priv = parse_private_key(f.read())
    ok = (priv.n == cert['pubkey'].n and priv.e == cert['pubkey'].e)
    print('证书 SHA1   : %s' % cert['sha1'])
    print('证书公钥位数: %d' % cert['pubkey'].n.bit_length())
    print('私钥模数位数: %d' % priv.n.bit_length())
    print('匹配        : %s' % ('是' if ok else '否'))
    return 0 if ok else 1


def cmd_resign(args):
    cert = load_cert(args.cert)
    with open(args.key, 'rb') as f:
        priv = parse_private_key(f.read())
    if priv.n != cert['pubkey'].n or priv.e != cert['pubkey'].e:
        print('错误：私钥与证书不匹配', file=sys.stderr)
        return 2

    alg = args.hash
    entries = read_zip(args.inp)
    keep = signable(entries)
    items = [(e.name, base64.b64encode(hashlib.new(alg, e.data).digest())) for e in keep]
    mf = build_manifest(items, alg)
    sections = []
    for s, e in split_blocks(mf):
        a = parse_attrs(mf[s:e])
        if b'Name' in a:
            sections.append((a[b'Name'], mf[s:e]))
    sf = build_sf(mf, sections, alg)
    pkcs7 = build_pkcs7(cert, rsa_sign(priv, sf, alg), alg)

    write_zip(args.out, keep, [(b'META-INF/MANIFEST.MF', mf),
                               (b'META-INF/CERT.SF', sf),
                               (b'META-INF/CERT.RSA', pkcs7)])
    print('已生成     : %s' % args.out)
    print('签名证书   : SHA1=%s' % cert['sha1'])
    print('摘要算法   : %s' % alg)
    print('条目数     : %d' % len(keep))
    r = verify_apk(args.out)
    print('自检       : %s' % ('通过' if r['ok'] else '失败'))
    if not r['ok']:
        for e in r['errors'][:12]:
            print('   - %s' % e)
        return 1
    return 0


# ---- 自检：临时密钥 + 自签证书，验证整条签名链路 ----

_SMALL_PRIMES = []


def _init_small_primes(limit=4000):
    if _SMALL_PRIMES:
        return
    sieve = bytearray([1]) * limit
    sieve[0] = sieve[1] = 0
    for i in range(2, int(limit ** 0.5) + 1):
        if sieve[i]:
            sieve[i * i::i] = bytearray(len(sieve[i * i::i]))
    _SMALL_PRIMES.extend(i for i in range(limit) if sieve[i])


def _is_prime(n):
    if n < 2:
        return False
    _init_small_primes()
    for p in _SMALL_PRIMES:
        if n % p == 0:
            return n == p
    d, s = n - 1, 0
    while d % 2 == 0:
        d //= 2
        s += 1
    for a in (2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37):
        x = pow(a, d, n)
        if x in (1, n - 1):
            continue
        for _ in range(s - 1):
            x = x * x % n
            if x == n - 1:
                break
        else:
            return False
    return True


def gen_test_key(bits=1024):
    import random
    rnd = random.SystemRandom()
    half = bits // 2
    while True:
        p = rnd.getrandbits(half) | (1 << (half - 1)) | 1
        q = rnd.getrandbits(half) | (1 << (half - 1)) | 1
        if p == q:
            continue
        if not _is_prime(p) or not _is_prime(q):
            continue
        n = p * q
        if n.bit_length() != bits:
            continue
        e = 65537
        d = pow(e, -1, (p - 1) * (q - 1))
        return RSAPrivateKey(n, e, d, p, q, d % (p - 1), d % (q - 1), pow(q, -1, p))


def make_self_signed(priv, cn=b'Test Signer'):
    name = der_tlv(0x30, der_tlv(0x31, der_tlv(0x30, der_oid('2.5.4.3') + der_tlv(0x13, cn))))
    alg = der_tlv(0x30, der_oid('1.2.840.113549.1.1.5') + der_tlv(0x05, b''))
    validity = der_tlv(0x30, der_tlv(0x17, b'250101000000Z') + der_tlv(0x17, b'350101000000Z'))
    nbytes = priv.n.to_bytes((priv.n.bit_length() + 7) // 8, 'big')
    ebytes = priv.e.to_bytes((priv.e.bit_length() + 7) // 8, 'big')
    pubkey = der_tlv(0x03, b'\x00' + der_tlv(0x30, der_int(priv.n) + der_int(priv.e)))
    spki = der_tlv(0x30, ALG_RSA + pubkey)
    tbs = der_tlv(0x30,
                  der_tlv(0xA0, der_int(2)) + der_int(1) + alg + name + validity + name + spki)
    sig = rsa_sign(priv, tbs, 'sha1')
    cert = der_tlv(0x30, tbs + alg + der_tlv(0x03, b'\x00' + sig))
    return parse_cert(cert)


def cmd_selftest(args):
    print('生成临时 RSA-2048 测试密钥 ...')
    priv = gen_test_key()
    cert = make_self_signed(priv)
    print('测试证书 SHA1: %s' % cert['sha1'])
    entries = read_zip(args.apk)
    keep = signable(entries)
    items = [(e.name, base64.b64encode(hashlib.sha1(e.data).digest())) for e in keep]
    mf = build_manifest(items, 'sha1')
    sections = []
    for s, e in split_blocks(mf):
        a = parse_attrs(mf[s:e])
        if b'Name' in a:
            sections.append((a[b'Name'], mf[s:e]))
    sf = build_sf(mf, sections, 'sha1')
    pkcs7 = build_pkcs7(cert, rsa_sign(priv, sf, 'sha1'), 'sha1')
    write_zip(args.out, keep, [(b'META-INF/MANIFEST.MF', mf),
                               (b'META-INF/CERT.SF', sf),
                               (b'META-INF/CERT.RSA', pkcs7)])
    print('已生成 %s' % args.out)
    r = verify_apk(args.out)
    print('自检: %s' % ('通过 —— 签名链路正确' if r['ok'] else '失败'))
    for e in r['errors'][:10]:
        print('   - %s' % e)
    # 确认条目内容未被改动（签名文件本身会被替换，不参与比较）
    orig = {e.name: e.data for e in entries if not is_signature_name(e.name)}
    new = {e.name: e.data for e in read_zip(args.out) if not is_signature_name(e.name)}
    bad = [n for n in orig if n in new and orig[n] != new[n]]
    missing = [n for n in orig if n not in new]
    print('内容一致性: 改动 %d 项, 丢失 %d 项' % (len(bad), len(missing)))
    return 0 if (r['ok'] and not bad and not missing) else 1


def main():
    ap = argparse.ArgumentParser(description='APK 重签名工具（Freescale 平台证书）')
    sub = ap.add_subparsers(dest='cmd', required=True)
    p = sub.add_parser('inspect'); p.add_argument('apk'); p.set_defaults(func=cmd_inspect)
    p = sub.add_parser('verify'); p.add_argument('apk'); p.set_defaults(func=cmd_verify)
    p = sub.add_parser('checkkey'); p.add_argument('--cert', required=True)
    p.add_argument('--key', required=True); p.set_defaults(func=cmd_checkkey)
    p = sub.add_parser('resign'); p.add_argument('--in', dest='inp', required=True)
    p.add_argument('--out', required=True); p.add_argument('--cert', required=True)
    p.add_argument('--key', required=True)
    p.add_argument('--hash', default='sha1', choices=['sha1', 'sha256'])
    p.set_defaults(func=cmd_resign)
    p = sub.add_parser('selftest'); p.add_argument('--apk', required=True)
    p.add_argument('--out', required=True); p.set_defaults(func=cmd_selftest)
    args = ap.parse_args()
    sys.exit(args.func(args) or 0)


if __name__ == '__main__':
    main()
