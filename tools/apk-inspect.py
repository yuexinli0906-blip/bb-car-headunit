#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""只读分析 APK：包名/版本/SDK/ABI/签名证书指纹。不修改任何输入文件。"""
import hashlib
import os
import struct
import sys
import zipfile

# ---------- DER / X.509 最小解析 ----------

def der_iter(data, off, end):
    """迭代 [off,end) 内的 DER TLV，返回 (tag, hdr_len, value_off, value_len, next_off)"""
    while off < end:
        if off + 2 > end:
            return
        tag = data[off]
        ln = data[off + 1]
        p = off + 2
        if ln & 0x80:
            n = ln & 0x7F
            if n == 0 or p + n > end:
                return
            ln = int.from_bytes(data[p:p + n], 'big')
            p += n
        if p + ln > end:
            return
        yield tag, p - off, p, ln, p + ln
        off = p + ln


def der_children(data, off, ln):
    return list(der_iter(data, off, off + ln))


def oid_str(data, off, ln):
    if ln < 1:
        return ''
    b = data[off:off + ln]
    out = [str(b[0] // 40), str(b[0] % 40)]
    v = 0
    for c in b[1:]:
        v = (v << 7) | (c & 0x7F)
        if not (c & 0x80):
            out.append(str(v))
            v = 0
    return '.'.join(out)


def read_string(data, off, ln):
    b = data[off:off + ln]
    try:
        return b.decode('utf-8', 'replace')
    except Exception:
        return repr(b)


def parse_name(data, off, ln):
    """解析 X.501 Name -> 可读字符串"""
    parts = []
    for tag, hl, vo, vl, nxt in der_children(data, off, ln):
        if tag != 0x31:
            continue
        for t2, h2, v2, l2, n2 in der_children(data, vo, vl):
            if t2 != 0x30:
                continue
            ch = list(der_children(data, v2, l2))
            if len(ch) >= 2 and ch[0][0] == 0x06:
                oid = oid_str(data, ch[0][2], ch[0][3])
                val = read_string(data, ch[1][2], ch[1][3])
                parts.append('%s=%s' % (oid, val))
    return ' | '.join(parts)


OID_CN = '2.5.4.3'
OID_O = '2.5.4.10'


def name_fields(data, off, ln):
    cn = o = ''
    for tag, hl, vo, vl, nxt in der_children(data, off, ln):
        if tag != 0x31:
            continue
        for t2, h2, v2, l2, n2 in der_children(data, vo, vl):
            if t2 != 0x30:
                continue
            ch = list(der_children(data, v2, l2))
            if len(ch) >= 2 and ch[0][0] == 0x06:
                oid = oid_str(data, ch[0][2], ch[0][3])
                val = read_string(data, ch[1][2], ch[1][3])
                if oid == OID_CN:
                    cn = val
                elif oid == OID_O:
                    o = val
    return cn, o


def parse_cert(data, off, ln):
    """data[off:off+ln] 是一个 X.509 Certificate"""
    cert = data[off:off + ln]
    info = {
        'sha256': hashlib.sha256(cert).hexdigest().upper(),
        'sha1': hashlib.sha1(cert).hexdigest().upper(),
        'size': ln,
    }
    top = list(der_children(cert, 0, len(cert)))
    if not top or top[0][0] != 0x30:
        return info
    body = list(der_children(cert, top[0][2], top[0][3]))
    if not body:
        return info
    tbs = body[0]
    info['tbs_tag'] = hex(tbs[0])
    inner = list(der_children(cert, tbs[2], tbs[3]))
    idx = 0
    if inner and inner[0][0] == 0xA0:  # [0] version
        idx = 1
    # serial
    if idx < len(inner) and inner[idx][0] == 0x02:
        info['serial'] = cert[inner[idx][2]:inner[idx][2] + inner[idx][3]].hex().upper()
        idx += 1
    # signature algorithm
    if idx < len(inner) and inner[idx][0] == 0x30:
        alg = list(der_children(cert, inner[idx][2], inner[idx][3]))
        if alg and alg[0][0] == 0x06:
            info['sigalg'] = oid_str(cert, alg[0][2], alg[0][3])
        idx += 1
    # issuer
    if idx < len(inner) and inner[idx][0] == 0x30:
        info['issuer'] = parse_name(cert, inner[idx][2], inner[idx][3])
        info['issuer_cn'], info['issuer_o'] = name_fields(cert, inner[idx][2], inner[idx][3])
        idx += 1
    # validity
    if idx < len(inner) and inner[idx][0] == 0x30:
        v = list(der_children(cert, inner[idx][2], inner[idx][3]))
        if len(v) >= 2:
            info['not_before'] = read_string(cert, v[0][2], v[0][3])
            info['not_after'] = read_string(cert, v[1][2], v[1][3])
        idx += 1
    # subject
    if idx < len(inner) and inner[idx][0] == 0x30:
        info['subject'] = parse_name(cert, inner[idx][2], inner[idx][3])
        info['subject_cn'], info['subject_o'] = name_fields(cert, inner[idx][2], inner[idx][3])
        idx += 1
    # subjectPublicKeyInfo
    if idx < len(inner) and inner[idx][0] == 0x30:
        spki = list(der_children(cert, inner[idx][2], inner[idx][3]))
        if len(spki) >= 2 and spki[1][0] == 0x03:
            bits = cert[spki[1][2]:spki[1][2] + spki[1][3]]
            info['pubkey_bytes'] = len(bits) - 1
            # 判断 RSA 模数长度
            try:
                rsa = list(der_children(bits, 1, len(bits) - 1))
                if len(rsa) >= 1 and rsa[0][0] == 0x02:
                    info['rsa_bits'] = (rsa[0][3] - 1) * 8
            except Exception:
                pass
    return info


def certs_from_pkcs7(data):
    """从 PKCS#7 / CMS SignedData 中取出所有证书"""
    out = []
    top = list(der_children(data, 0, len(data)))
    if not top or top[0][0] != 0x30:
        return out
    body = list(der_children(data, top[0][2], top[0][3]))
    # ContentInfo: OID + [0]
    if len(body) < 2 or body[0][0] != 0x06:
        return out
    oid = oid_str(data, body[0][2], body[0][3])
    if oid != '1.2.840.113549.1.7.2':
        return out
    ctx = body[1]
    sd = list(der_children(data, ctx[2], ctx[3]))
    if not sd or sd[0][0] != 0x30:
        return out
    items = list(der_children(data, sd[0][2], sd[0][3]))
    for tag, hl, vo, vl, nxt in items:
        if tag == 0xA0:  # [0] IMPLICIT certificates
            for t2, h2, v2, l2, n2 in der_children(data, vo, vl):
                if t2 == 0x30:
                    out.append(parse_cert(data, v2, l2))
    return out


# ---------- AndroidManifest 二进制 XML ----------

RES_STRING_POOL = 0x0001
RES_XML_START_ELEMENT = 0x0102
RES_XML_END_ELEMENT = 0x0103
RES_XML_RESOURCE_MAP = 0x0180

ATTR_VERSION_CODE = 0x0101021B
ATTR_VERSION_NAME = 0x0101021C
ATTR_MIN_SDK = 0x0101020C
ATTR_TARGET_SDK = 0x01010270


def parse_string_pool(data, off):
    (typ, hdr, size) = struct.unpack_from('<HHI', data, off)
    (count, style_count, flags, strings_start, styles_start) = struct.unpack_from('<IIIII', data, off + 8)
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from('<%dI' % count, data, off + hdr)
    base = off + strings_start
    strings = []
    for i in range(count):
        p = base + offsets[i]
        if utf8:
            # utf16 length (1-2 bytes), utf8 length (1-2 bytes)
            n = data[p]
            p += 2 if n & 0x80 else 1
            n = data[p]
            p += 2 if n & 0x80 else 1
            end = data.index(b'\x00', p)
            strings.append(data[p:end].decode('utf-8', 'replace'))
        else:
            n = struct.unpack_from('<H', data, p)[0]
            p += 2
            if n & 0x8000:
                n2 = struct.unpack_from('<H', data, p)[0]
                p += 2
                n = ((n & 0x7FFF) << 16) | n2
            s = data[p:p + n * 2].decode('utf-16-le', 'replace')
            strings.append(s)
    return strings


def parse_axml(data):
    res = {'package': None, 'versionCode': None, 'versionName': None,
           'minSdk': None, 'targetSdk': None, 'elements': []}
    if len(data) < 8:
        return res
    typ, hdr, size = struct.unpack_from('<HHI', data, 0)
    if typ != 0x0003:
        res['error'] = 'not AXML (type=%#x)' % typ
        return res
    off = hdr
    strings = []
    resmap = []
    while off + 8 <= len(data):
        ctype, chead, csize = struct.unpack_from('<HHI', data, off)
        if csize == 0:
            break
        if ctype == RES_STRING_POOL:
            strings = parse_string_pool(data, off)
        elif ctype == RES_XML_RESOURCE_MAP:
            n = (csize - chead) // 4
            resmap = list(struct.unpack_from('<%dI' % n, data, off + chead))
        elif ctype == RES_XML_START_ELEMENT:
            line, comment, ns, name = struct.unpack_from('<IIII', data, off + 8)
            attr_start, attr_size, attr_count = struct.unpack_from('<HHH', data, off + 24)
            elem_name = strings[name] if name < len(strings) else '?'
            attrs = {}
            p = off + 16 + attr_start
            for i in range(attr_count):
                a_ns, a_name, a_raw, a_size, a_res0, a_type, a_data = struct.unpack_from('<IIIHBBI', data, p)
                nm = strings[a_name] if a_name < len(strings) else ''
                rid = resmap[a_name] if a_name < len(resmap) else 0
                if a_type == 0x03:  # string
                    val = strings[a_data] if a_data < len(strings) else ''
                elif a_type == 0x10:  # int dec
                    val = a_data
                elif a_type == 0x11:  # int hex
                    val = a_data
                else:
                    val = a_data
                key = nm or ('res%08X' % rid)
                attrs[key] = val
                if rid == ATTR_VERSION_CODE:
                    res['versionCode'] = a_data
                elif rid == ATTR_VERSION_NAME:
                    res['versionName'] = strings[a_data] if a_data < len(strings) else None
                elif rid == ATTR_MIN_SDK:
                    res['minSdk'] = a_data
                elif rid == ATTR_TARGET_SDK:
                    res['targetSdk'] = a_data
                if nm == 'package' and a_type == 0x03:
                    res['package'] = strings[a_data] if a_data < len(strings) else None
                p += attr_size if attr_size else 20
            res['elements'].append((elem_name, attrs))
        off += csize
    return res


# ---------- APK 汇总 ----------

def apk_sig_scheme(zf_bytes_tail, path):
    """检测 APK Signature Scheme v2/v3 块"""
    with open(path, 'rb') as f:
        data = f.read()
    idx = data.rfind(b'APK Sig Block 42')
    if idx < 0:
        return None
    # 块大小在 magic 之前 8 字节
    size2 = struct.unpack_from('<Q', data, idx - 8)[0]
    start = idx - 8 - size2 + 8
    block = data[start:idx - 8]
    schemes = []
    off = 0
    while off + 12 <= len(block):
        ln, sid = struct.unpack_from('<QI', block, off)
        if ln == 0 or off + 8 + ln > len(block):
            break
        schemes.append(sid)
        off += 8 + ln
    return {'block_offset': start, 'ids': schemes}


def analyze(path):
    out = {'file': os.path.basename(path), 'path': path,
           'size': os.path.getsize(path),
           'sha256': hashlib.sha256(open(path, 'rb').read()).hexdigest().upper()}
    try:
        zf = zipfile.ZipFile(path)
    except Exception as e:
        out['error'] = 'not a zip: %s' % e
        return out
    names = zf.namelist()
    out['entries'] = len(names)
    out['dex'] = sorted(n for n in names if n.endswith('.dex'))
    abis = sorted({n.split('/')[1] for n in names if n.startswith('lib/') and n.count('/') >= 2})
    out['abis'] = abis
    out['libs'] = sorted({n.split('/')[-1] for n in names if n.startswith('lib/') and n.endswith('.so')})[:40]
    out['meta_inf'] = sorted(n for n in names if n.startswith('META-INF/'))
    out['assets_top'] = sorted({n.split('/')[1] for n in names if n.startswith('assets/') and n.count('/') >= 2})[:40]
    # manifest
    try:
        axml = zf.read('AndroidManifest.xml')
        m = parse_axml(axml)
        out['manifest'] = {k: v for k, v in m.items() if k != 'elements'}
        out['manifest_elements'] = [e[0] for e in m.get('elements', [])][:60]
        out['uses_sdk_elem'] = [e for e in m.get('elements', []) if e[0] == 'uses-sdk']
    except KeyError:
        out['manifest'] = {'error': 'no AndroidManifest.xml'}
    # 签名
    sigs = []
    for n in out['meta_inf']:
        low = n.lower()
        if low.endswith(('.rsa', '.dsa', '.ec')):
            raw = zf.read(n)
            cs = certs_from_pkcs7(raw)
            sigs.append({'file': n, 'certs': cs})
    out['v1_signature'] = sigs
    try:
        out['sig_block'] = apk_sig_scheme(None, path)
    except Exception as e:
        out['sig_block'] = {'error': str(e)}
    zf.close()
    return out


def main():
    paths = sys.argv[1:]
    for p in paths:
        r = analyze(p)
        print('=' * 78)
        print('FILE      : %s' % r['file'])
        print('SIZE      : %,d bytes'.replace(',', '') % r['size'] if False else 'SIZE      : %d bytes' % r['size'])
        print('SHA256    : %s' % r['sha256'])
        if 'error' in r:
            print('ERROR     : %s' % r['error'])
            continue
        m = r.get('manifest', {})
        print('PACKAGE   : %s' % m.get('package'))
        print('VERSION   : code=%s name=%s' % (m.get('versionCode'), m.get('versionName')))
        print('SDK       : min=%s target=%s' % (m.get('minSdk'), m.get('targetSdk')))
        print('ABIS      : %s' % (', '.join(r['abis']) or '(none)'))
        print('DEX       : %d  %s' % (len(r['dex']), ', '.join(os.path.basename(x) for x in r['dex'])))
        print('ASSETS    : %s' % (', '.join(r['assets_top']) or '(none)'))
        print('SIGBLOCK  : %s' % r.get('sig_block'))
        for s in r['v1_signature']:
            for c in s['certs']:
                print('CERT[%s]' % s['file'])
                print('   SHA256 : %s' % c.get('sha256'))
                print('   SHA1   : %s' % c.get('sha1'))
                print('   SUBJ   : %s' % c.get('subject'))
                print('   ISSUER : %s' % c.get('issuer'))
                print('   VALID  : %s ~ %s' % (c.get('not_before'), c.get('not_after')))
                print('   KEY    : rsa_bits=%s pubkey_bytes=%s sigalg=%s' % (c.get('rsa_bits'), c.get('pubkey_bytes'), c.get('sigalg')))
        print('META-INF  : %s' % ', '.join(r['meta_inf'][:20]))


if __name__ == '__main__':
    main()
