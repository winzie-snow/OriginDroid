"""OriginDroid 0.1 — read-only Android 15 host and OTA diagnostics.
Run python OriginDroid.py [update.zip or payload.bin] in Termux.
No root, extraction, mounts, network or firmware execution.
"""
import argparse, json, os, platform, shutil, struct, subprocess, zipfile
from pathlib import Path

def host():
    result = dict(machine=platform.machine(), kernel=platform.release(),
                  page_bytes=os.sysconf("SC_PAGE_SIZE"),
                  home_free_GiB=round(shutil.disk_usage(Path.home()).free/2**30, 2))
    prop = "/system/bin/getprop"
    if os.path.isfile(prop):
        for key in ("ro.product.model", "ro.build.version.sdk", "ro.soc.model",
                    "ro.product.cpu.abilist64", "ro.build.version.release"):
            result[key] = subprocess.check_output([prop,key],text=True,timeout=5).strip()
        result["android15_arm64"] = (result["ro.build.version.sdk"]=="35" and
                                    "arm64-v8a" in result["ro.product.cpu.abilist64"].split(","))
    return result

# Wire fields from AOSP system/update_engine/update_metadata.proto.
def varint(buf,i):
    n=0
    for shift in range(0,70,7):
        if i>=len(buf): break
        b=buf[i]
        i+=1
        n |= (b & 127)<<shift
        if b<128 and n<2**64: return n,i
    raise ValueError("Invalid protobuf integer")

def fields(buf):
    i=0
    while i<len(buf):
        tag,i=varint(buf,i)
        key,wire=tag>>3,tag&7
        if not key: raise ValueError("Invalid field")
        if wire==0: val,i=varint(buf,i)
        else:
            if wire==2: size,i=varint(buf,i)
            elif wire in (1,5): size=8 if wire==1 else 4
            else: raise ValueError("Unsupported wire type")
            if size>len(buf)-i: raise ValueError("Truncated field")
            val=buf[i:i+size]
            i+=size
        yield key,wire,val

def payload(f):
    header=f.read(24)
    if len(header)!=24 or header[:4]!=b'CrAU': raise ValueError("Expected Android A/B payload")
    version,length,_=struct.unpack(">QQI",header[4:])
    if version!=2 or not 0<length<=64*1024**2: raise ValueError("Expected v2 manifest up to 64 MiB")
    buf=f.read(length)
    if len(buf)!=length: raise ValueError("Incomplete manifest")
    parts={}
    for k,w,data in fields(memoryview(buf)):
        if (k,w)!=(13,2): continue
        name,size,old=None,None,False
        for key,wire,v in fields(data):
            if wire!=2: continue
            if key==1: name=bytes(v).decode("ascii")
            if key==6: old=True
            if key==7: size=next((n for a,b,n in fields(v) if (a,b)==(1,0)),None)
        if not name or name in parts: raise ValueError("Missing or duplicate partition name")
        parts[name]={"bytes":size,"references_old_image":old}
    if not parts: raise ValueError("No partitions in manifest")
    return parts

def inspect(path):
    meta={}
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            names=[n for n in z.namelist() if n.split('/')[-1]=='payload.bin']
            if len(names)!=1: raise ValueError("Expected one payload.bin in OTA ZIP")
            key=names[0][:-11]+"META-INF/com/android/metadata"
            if key in z.namelist():
                with z.open(key) as f:
                    for line in f.read(131072).decode(errors="replace").splitlines():
                        k,_,v=line.partition("=")
                        if k in ("post-sdk-level","post-build","ota-type","pre-build-incremental"):
                            meta[k]=v
            with z.open(names[0]) as f: parts=payload(f)
    else:
        with open(path,"rb") as f: parts=payload(f)
    warnings=[]
    if meta.get("post-sdk-level")!="35": warnings.append("Android 15 (API 35) missing or mismatched")
    if any(p["references_old_image"] for p in parts.values()) or "pre-build-incremental" in meta:
        warnings.append("Possible incremental OTA. Prefer a full package.")
    missing=sorted({"system","vendor","system_ext","product"}-parts.keys())
    if missing: warnings.append("Check absent or merged partitions: "+", ".join(missing))
    return dict(metadata=meta,partitions=parts,warnings=warnings)

if __name__=="__main__":
    cli=argparse.ArgumentParser(description=__doc__)
    cli.add_argument("firmware",nargs="?")
    args=cli.parse_args()
    try:
        report={"target":"OriginOS 5 / Android 15 / ARM64","host":host(),
                "scope":"Inventory only. Firmware authenticity, OriginOS edition and bootability unverified."}
        if args.firmware: report["ota"]=inspect(args.firmware)
        print(json.dumps(report,indent=2))
    except (ValueError,OSError,RuntimeError,zipfile.BadZipFile,subprocess.SubprocessError,EOFError) as exc:
        cli.error(str(exc))
