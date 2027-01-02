#!/usr/bin/env python3
"""Bounded read-only PE inspection of the exact official llama.cpp CPU ZIP.
No model, extraction, runtime launch, or DLL loading from inspected bytes.
Static module graph is evidence, not a dynamic Windows loader closure.
"""
import hashlib
import json
import re
import struct
import xml.etree.ElementTree as ET

MAX_PE = 256 * 1024 * 1024
MAX_SECTIONS = 96
MAX_DIRECTORY = 16 * 1024 * 1024
MAX_DESCRIPTORS = 512
MAX_THUNKS = 16_384
MAX_EXPORTS = 65_536
MAX_MANIFEST = 128 * 1024
MAX_RESOURCE_ENTRIES = 512
MAX_SYMBOL = 512
MODULE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,94}\.dll", re.ASCII | re.IGNORECASE)
DEVICE = re.compile(r"(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)", re.ASCII | re.IGNORECASE)
APISET = re.compile(r"(?:api|ext)-ms-[a-z0-9][a-z0-9-]{1,90}-l[0-9]+-[0-9]+-[0-9]+\.dll", re.ASCII)
class PEError(Exception):
    pass

def require(ok, category):
    if not ok:
        raise PEError(category)

def module_name(value):
    require(isinstance(value,str) and MODULE.fullmatch(value) is not None and ".." not in value and DEVICE.match(value) is None,
            "PE_MODULE_NAME")
    return value.lower()

def symbol_name(value):
    require(isinstance(value,str) and 0<len(value)<=MAX_SYMBOL
            and all(0x21<=ord(c)<=0x7e for c in value),"PE_SYMBOL_NAME")
    return value

def digest_names(values):
    # Exact bounded public symbol identities are validated, while only
    # count/digest are emitted in the graph receipt.
    return hashlib.sha256(json.dumps(sorted(values),separators=(",",":"),ensure_ascii=True).encode("ascii")).hexdigest()

class PE:
    def __init__(self, raw):
        require(type(raw) is bytes and 64<=len(raw)<=MAX_PE and raw[:2]==b"MZ","PE_DOS")
        self.raw=raw
        pe=self.u32(0x3c)
        require(64<=pe<=len(raw)-24 and raw[pe:pe+4]==b"PE\0\0","PE_SIGNATURE")
        machine,count,_,_,_,optional_size,characteristics=self.unpack("<HHIIIHH",pe+4)
        require(machine==0x8664 and 1<=count<=MAX_SECTIONS and characteristics&0x0002,"PE_AMD64")
        optional=pe+24
        require(112<=optional_size<=4096 and optional+optional_size+40*count<=len(raw),"PE_OPTIONAL_BOUND")
        require(self.u16(optional)==0x20b,"PE32_PLUS")
        self.image_size=self.u32(optional+56)
        self.header_size=self.u32(optional+60)
        require(0<self.image_size<=1024*1024*1024 and
                optional+optional_size+40*count<=self.header_size<=min(len(raw),self.image_size),"PE_IMAGE_BOUND")
        n=self.u32(optional+108)
        require(n<=16 and 112+n*8<=optional_size,"PE_DIRECTORY_COUNT")
        self.dirs=[]
        for k in range(n):
            addr,size=self.unpack("<II",optional+112+k*8)
            require((addr==0)==(size==0),"PE_DIRECTORY_PARTIAL")
            if addr:
                upper=len(raw) if k==4 else self.image_size
                require(size<=MAX_DIRECTORY and addr<upper and size<=upper-addr,"PE_DIRECTORY_BOUND")
            self.dirs.append((addr,size))
        self.dirs+= [(0,0)]*(16-n)
        self.sections=[]
        raw_ranges=[(0,self.header_size)]
        va_ranges=[(0,self.header_size)]
        for k in range(count):
            off=optional+optional_size+k*40
            vsize,va,rsize,rptr=self.unpack("<IIII",off+8)
            extent=max(vsize,rsize)
            require(0<extent<=self.image_size and self.header_size<=va<self.image_size
                    and extent<=self.image_size-va,"PE_SECTION_VIRTUAL")
            require((rsize==0 and rptr==0) or
                    (rsize>0 and self.header_size<=rptr<len(raw) and rsize<=len(raw)-rptr),
                    "PE_SECTION_RAW")
            va_ranges.append((va,va+extent))
            if rsize: raw_ranges.append((rptr,rptr+rsize))
            self.sections.append((va,rsize,rptr))
        for spans in (raw_ranges,va_ranges):
            sorted_spans=sorted(spans)
            require(all(sorted_spans[k-1][1]<=sorted_spans[k][0] for k in range(1,len(sorted_spans))),
                    "PE_AMBIGUOUS_SECTION")

    def unpack(self,fmt,offset):
        size=struct.calcsize(fmt)
        require(type(offset) is int and 0<=offset<=len(self.raw)-size,"PE_FILE_BOUND")
        return struct.unpack_from(fmt,self.raw,offset)
    def u16(self,off): return self.unpack("<H",off)[0]
    def u32(self,off): return self.unpack("<I",off)[0]
    def locate(self,rva,size=1):
        require(type(rva) is int and type(size) is int and size>0 and 0<=rva<self.image_size
                and size<=self.image_size-rva,"PE_RVA_BOUND")
        spans=[]
        if rva<self.header_size and size<=self.header_size-rva:
            spans.append((rva,self.header_size-rva))
        for va,rsize,rptr in self.sections:
            if rsize and va<=rva<va+rsize and size<=va+rsize-rva:
                spans.append((rptr+rva-va,va+rsize-rva))
        require(len(spans)==1,"PE_RVA_UNBACKED_OR_AMBIGUOUS")
        return spans[0]
    def at(self,rva,size):
        off,_=self.locate(rva,size)
        return self.raw[off:off+size]
    def unpack_rva(self,fmt,rva):
        return struct.unpack(fmt,self.at(rva,struct.calcsize(fmt)))
    def string(self,rva,limit=MAX_SYMBOL):
        off,remaining=self.locate(rva)
        end=self.raw.find(b"\0",off,off+min(remaining,limit+1))
        require(end>off,"PE_STRING_TERMINATOR")
        data=self.raw[off:end]
        require(all(0x21<=b<=0x7e for b in data),"PE_STRING_ASCII")
        return data.decode("ascii")
    def module(self,rva):
        return module_name(self.string(rva,100))
    def thunks(self,rva):
        require(rva!=0,"PE_THUNK_MISSING")
        result=[]
        for idx in range(MAX_THUNKS+1):
            value=self.unpack_rva("<Q",rva+idx*8)[0]
            if value==0:
                require(result,"PE_THUNK_EMPTY")
                return result
            require(idx<MAX_THUNKS,"PE_THUNK_COUNT")
            if value&0x8000000000000000:
                require(value&0x7fffffffffff0000==0 and value&0xffff!=0,"PE_ORDINAL")
                result.append("#"+str(value&0xffff))
            else:
                require(value<=0xffffffff and value!=0,"PE_THUNK_RVA")
                self.at(value,2)
                result.append(symbol_name(self.string(value+2)))
        raise PEError("PE_THUNK_TERMINATOR")
    def descriptors(self,index,width):
        addr,size=self.dirs[index]
        if not addr:return []
        require(size>=width and size<=MAX_DESCRIPTORS*width+width,"PE_DESCRIPTOR_BOUND")
        data=self.at(addr,size)
        rows=[]
        for offset in range(0,size-width+1,width):
            row=data[offset:offset+width]
            if not any(row):
                require(not any(data[offset+width:]),"PE_DESCRIPTOR_TRAILING")
                return rows
            require(len(rows)<MAX_DESCRIPTORS,"PE_DESCRIPTOR_COUNT")
            rows.append(row)
        raise PEError("PE_DESCRIPTOR_TERMINATOR")
    def imports(self,delay=False):
        result={}
        if delay:
            # Delay IAT entries refer to helper thunks, not the unbound
            # import lookup entries. This parser does not qualify that
            # distinct loader contract or bound/unload delay tables.
            require(not self.dirs[13][0],"PE_DELAY_IMPORT_UNQUALIFIED")
            return result
        require(not self.dirs[11][0],"PE_BOUND_IMPORT")
        iat_directory,iat_size=self.dirs[12]
        for row in self.descriptors(1,20):
            lookup,stamp,chain,name,iat=struct.unpack("<5I",row)
            require(name and iat,"PE_IMPORT_DESCRIPTOR")
            require(stamp==0 and chain==0,"PE_BOUND_IMPORT")
            lookup=lookup or iat
            module=self.module(name)
            require(module not in result,"PE_DUPLICATE_IMPORT_MODULE")
            values=self.thunks(lookup)
            # Validate the whole contiguous lookup and address tables,
            # including the null terminator. Unbound IAT and ILT must agree.
            extent=(len(values)+1)*8
            lookup_data=self.at(lookup,extent)
            iat_data=self.at(iat,extent)
            require(lookup==iat or lookup+extent<=iat or iat+extent<=lookup,
                    "PE_IAT_OVERLAP")
            require(iat_data==lookup_data and iat_data[-8:]==bytes(8),"PE_IAT_MISMATCH")
            require(not iat_directory or (iat_directory<=iat and iat+extent<=iat_directory+iat_size),
                    "PE_IAT_DIRECTORY")
            require(sum(len(v) for v in result.values())+len(values)<=65536,"PE_IMPORT_SYMBOL_BUDGET")
            result[module]=values
        return result
    def forwards(self):
        addr,size=self.dirs[0]
        if not addr:return {}
        require(size>=40,"PE_EXPORT_BOUND")
        fields=self.unpack_rva("<IIHHIIIIIII",addr)
        _,_,_,_,name,base,functions,names,func_table,name_table,ord_table=fields
        require(0<functions<=MAX_EXPORTS and names<=functions and func_table,"PE_EXPORT_COUNT")
        self.string(name,100)
        # Validate pointers and ordinal indices for the named part too.
        table=self.at(func_table,functions*4)
        if names:
            name_bytes=self.at(name_table,names*4)
            ord_bytes=self.at(ord_table,names*2)
            for idx in range(names):
                symbol_name(self.string(struct.unpack_from("<I",name_bytes,idx*4)[0]))
                require(struct.unpack_from("<H",ord_bytes,idx*2)[0]<functions,"PE_EXPORT_ORDINAL")
        result={}
        for idx in range(functions):
            entry=struct.unpack_from("<I",table,idx*4)[0]
            if not entry:continue
            require(entry<self.image_size,"PE_EXPORT_RVA")
            if addr<=entry<addr+size:
                # Forwarder must terminate wholly within the export directory.
                forward=self.string(entry,min(MAX_SYMBOL,addr+size-entry-1))
                module,sep,symbol=forward.rpartition(".")
                require(sep and module and symbol,"PE_FORWARDER")
                if not module.lower().endswith(".dll"):module+=".dll"
                module=module_name(module)
                if symbol.startswith("#"):
                    require(symbol[1:].isdecimal() and 0<int(symbol[1:])<=65535,"PE_FORWARDER_ORDINAL")
                else:symbol_name(symbol)
                result.setdefault(module,[]).append(symbol)
        return result
    def manifests(self):
        addr,size=self.dirs[2]
        if not addr:return [],False
        require(16<=size<=MAX_DIRECTORY,"PE_RESOURCE_BOUND")
        resource=self.at(addr,size)
        seen=set()
        def entries(offset,depth):
            require(depth<=2 and offset not in seen and 0<=offset<=len(resource)-16,
                    "PE_RESOURCE_DIRECTORY")
            seen.add(offset)
            named,ids=struct.unpack_from("<HH",resource,offset+12)
            count=named+ids
            require(count<=MAX_RESOURCE_ENTRIES and offset+16+count*8<=len(resource),
                    "PE_RESOURCE_COUNT")
            rows=[]
            for index in range(count):
                key,child=struct.unpack_from("<II",resource,offset+16+index*8)
                require((index<named)==bool(key&0x80000000),"PE_RESOURCE_NAME_ORDER")
                if key&0x80000000:
                    string_offset=key&0x7fffffff
                    require(string_offset<=len(resource)-2,"PE_RESOURCE_NAME_BOUND")
                    length=struct.unpack_from("<H",resource,string_offset)[0]
                    require(0<length<=256 and string_offset+2+length*2<=len(resource),"PE_RESOURCE_NAME_BOUND")
                    label=resource[string_offset+2:string_offset+2+length*2].decode("utf-16le","strict")
                    key=("named",label)
                else:
                    require(key<=65535,"PE_RESOURCE_ID")
                    key=("id",key)
                require(all(old!=key for old,_ in rows),"PE_RESOURCE_DUPLICATE")
                rows.append((key,child))
            return rows
        root=entries(0,0)
        named_type=any(key[0]=="named" for key,_ in root)
        manifests=[]
        for key,child in root:
            if key!=("id",24):continue
            require(child&0x80000000,"PE_MANIFEST_TYPE")
            for ident,langdir in entries(child&0x7fffffff,1):
                require(langdir&0x80000000,"PE_MANIFEST_NAME")
                for lang,data_ptr in entries(langdir&0x7fffffff,2):
                    require(not data_ptr&0x80000000 and data_ptr<=len(resource)-16,"PE_MANIFEST_DATA")
                    rva,length,codepage,reserved=struct.unpack_from("<IIII",resource,data_ptr)
                    require(0<length<=MAX_MANIFEST and reserved==0 and len(manifests)<16,"PE_MANIFEST_BOUND")
                    raw=self.at(rva,length)
                    try:
                        if raw.startswith((b"\xff\xfe",b"\xfe\xff")):text=raw.decode("utf-16","strict")
                        elif raw.startswith(b"\xef\xbb\xbf"):text=raw.decode("utf-8-sig","strict")
                        else:text=raw.decode("utf-8","strict")
                        require("\x00" not in text and "<!DOCTYPE" not in text.upper()
                                and "<!ENTITY" not in text.upper(),"PE_MANIFEST_DTD")
                        node=ET.fromstring(text)
                    except (UnicodeError,ET.ParseError):
                        raise PEError("PE_MANIFEST_XML") from None
                    nodes=list(node.iter())
                    require(0<len(nodes)<=2048 and node.tag.rsplit("}",1)[-1]=="assembly","PE_MANIFEST_STRUCTURE")
                    labels=[item.tag.rsplit("}",1)[-1].lower() for item in nodes]
                    manifests.append({"sha256":hashlib.sha256(raw).hexdigest(),"bytes":length,
                        "dependency_nodes":sum(x in ("dependency","dependentassembly") for x in labels),
                        "assembly_identity_nodes":sum(x=="assemblyidentity" for x in labels),
                        "redirection_nodes":sum(x in ("file","comclass","typelib","windowclass","packageDependency".lower()) for x in labels)})
        return manifests,named_type

    def inventory(self):
        def rows(table):
            return [{"module":k,"symbols":len(v),"symbol_sha256":digest_names(v)} for k,v in sorted(table.items())]
        normal=self.imports()
        delay=self.imports(True)
        forwards=self.forwards()
        manifest,named_resource=self.manifests()
        return {"imports":rows(normal),"delay_imports":rows(delay),"forwarded_modules":rows(forwards),
                "manifests":manifest,"named_resource_types":named_resource,
                "certificate_directory_present":bool(self.dirs[4][0])}

def test_fixture():
    # One deliberately tiny synthetic PE32+ with fixed valid normal import,
    # separate normal lookup/IAT, forwarder and RT_MANIFEST. No code or launch.
    raw=bytearray(0x1200)
    raw[:2]=b"MZ";struct.pack_into("<I",raw,0x3c,0x80);raw[0x80:0x84]=b"PE\0\0"
    struct.pack_into("<HHIIIHH",raw,0x84,0x8664,1,0,0,0,240,2)
    opt=0x98;struct.pack_into("<H",raw,opt,0x20b)
    struct.pack_into("<II",raw,opt+56,0x2000,0x200)
    struct.pack_into("<I",raw,opt+108,16)
    for idx,rva,size in [(0,0x1100,0x100),(1,0x1200,40),(2,0x1400,0x100),(12,0x1540,16)]:
        struct.pack_into("<II",raw,opt+112+idx*8,rva,size)
    sec=opt+240;raw[sec:sec+6]=b".rdata";struct.pack_into("<IIII",raw,sec+8,0x1000,0x1000,0x1000,0x200)
    def at(rva):return 0x200+rva-0x1000
    def put(rva,data):raw[at(rva):at(rva)+len(data)]=data
    def pack(rva,fmt,*v):struct.pack_into(fmt,raw,at(rva),*v)
    pack(0x1100,"<IIHHIIIIIII",0,0,0,0,0x1150,1,1,0,0x1140,0,0)
    pack(0x1140,"<I",0x1160);put(0x1150,b"fixture.dll\0");put(0x1160,b"NTDLL.RtlAllocateHeap\0")
    pack(0x1200,"<5I",0x1510,0,0,0x1500,0x1540);put(0x1500,b"KERNEL32.dll\0")
    pack(0x1510,"<QQ",0x1530,0);put(0x1530,b"\0\0GetTickCount\0")
    pack(0x1540,"<QQ",0x1530,0)
    pack(0x1300,"<8I",1,0x1560,0x15a0,0x15b0,0x15b0,0,0,0)
    put(0x1560,b"api-ms-win-core-synch-l1-2-0.dll\0")
    pack(0x15b0,"<QQ",0x8000000000000001,0)
    for rva,key,child in [(0x1400,24,0x80000020),(0x1420,1,0x80000040),(0x1440,1033,0x60)]:
        pack(rva+12,"<HH",0,1);pack(rva+16,"<II",key,child)
    manifest=b'<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0"><assemblyIdentity name="fixture"/></assembly>'
    pack(0x1460,"<IIII",0x1700,len(manifest),65001,0);put(0x1700,manifest)
    return raw,at

def selftest():
    raw,at=test_fixture()
    report=PE(bytes(raw)).inventory()
    require(report["imports"][0]["module"]=="kernel32.dll" and report["imports"][0]["symbols"]==1,
            "SELF_NORMAL")
    require(report["delay_imports"]==[],"SELF_DELAY")
    # Reserved DOS names are case-insensitive and remain reserved before
    # additional suffixes. Check module_name directly, not unrelated parse failures.
    reserved=["CON","PRN","AUX","NUL"]+[f"{prefix}{n}" for prefix in ("COM","LPT") for n in range(1,10)]
    for base in reserved:
        try:module_name(base.swapcase()+".extra.dll")
        except PEError as exc:require(str(exc)=="PE_MODULE_NAME","SELF_DEVICE_CATEGORY")
        else:raise PEError("SELF_DEVICE_NAME")
    require(module_name("com10.dll")=="com10.dll" and module_name("conhost.dll")=="conhost.dll","SELF_DEVICE_NEAR")
    require(report["forwarded_modules"][0]["module"]=="ntdll.dll","SELF_FORWARD")
    require(len(report["manifests"])==1 and report["manifests"][0]["dependency_nodes"]==0 and report["manifests"][0]["assembly_identity_nodes"]==1,"SELF_MANIFEST")
    cases=[]
    def mutate(label,fn):
        data=bytearray(raw);fn(data);cases.append((label,data))
    mutate("machine",lambda x:struct.pack_into("<H",x,0x84,0x14c))
    mutate("partial_directory",lambda x:struct.pack_into("<I",x,0x98+112+8,0))
    mutate("import_path",lambda x:x.__setitem__(slice(at(0x1500),at(0x1500)+13),b"../evil.dll\0\0"))
    mutate("device_import",lambda x:x.__setitem__(slice(at(0x1500),at(0x1500)+13),b"CON.dll\0"+b"\0"*5))
    mutate("import_no_terminator",lambda x:x.__setitem__(slice(at(0x1214),at(0x1214)+20),b"X"*20))
    mutate("delay_unqualified",lambda x:struct.pack_into("<II",x,0x98+112+13*8,0x1300,64))
    mutate("bound_timestamp",lambda x:struct.pack_into("<I",x,at(0x1200)+4,1))
    mutate("bound_chain",lambda x:struct.pack_into("<I",x,at(0x1200)+8,1))
    mutate("bound_directory",lambda x:struct.pack_into("<II",x,0x98+112+11*8,0x1300,64))
    mutate("iat_value",lambda x:struct.pack_into("<Q",x,at(0x1540),0x1532))
    mutate("iat_terminator",lambda x:struct.pack_into("<Q",x,at(0x1548),0x1530))
    mutate("iat_extent",lambda x:struct.pack_into("<II",x,0x98+112+12*8,0x1540,8))
    mutate("iat_unbacked",lambda x:struct.pack_into("<I",x,at(0x1200)+16,0x900))
    def overlapping_iat(x):
        struct.pack_into("<I",x,at(0x1200)+16,0x1518)
        struct.pack_into("<II",x,0x98+112+12*8,0x1518,16)
    mutate("iat_overlap",overlapping_iat)
    mutate("forwarder_path",lambda x:x.__setitem__(slice(at(0x1160),at(0x1160)+21),b"../evil.Symbol\0"+b"\0"*6))
    mutate("resource_cycle",lambda x:struct.pack_into("<I",x,at(0x1420)+20,0x80000000))
    mutate("manifest_dtd",lambda x:x.__setitem__(slice(at(0x1700),at(0x1700)+9),b"<!DOCTYPE"))
    mutate("directory_outside",lambda x:struct.pack_into("<I",x,0x98+112+8,0x1ff0))
    mutate("unbacked_thunk",lambda x:struct.pack_into("<I",x,at(0x1200),0x1fff))
    def duplicate_import(x):
        struct.pack_into("<I",x,0x98+112+8+4,60)
        x[at(0x1214):at(0x1214)+20]=x[at(0x1200):at(0x1200)+20]
    mutate("duplicate_import_module",duplicate_import)
    def overlapping_section(x):
        struct.pack_into("<H",x,0x86,2)
        x[0x98+240+40:0x98+240+80]=x[0x98+240:0x98+240+40]
    mutate("overlapping_section",overlapping_section)
    exact_categories={
        "device_import":"PE_MODULE_NAME",
        "delay_unqualified":"PE_DELAY_IMPORT_UNQUALIFIED",
        "bound_timestamp":"PE_BOUND_IMPORT","bound_chain":"PE_BOUND_IMPORT",
        "bound_directory":"PE_BOUND_IMPORT","iat_value":"PE_IAT_MISMATCH",
        "iat_terminator":"PE_IAT_MISMATCH","iat_extent":"PE_IAT_DIRECTORY",
        "iat_unbacked":"PE_RVA_UNBACKED_OR_AMBIGUOUS","iat_overlap":"PE_IAT_OVERLAP",
    }
    for label,candidate in cases:
        try:PE(bytes(candidate)).inventory()
        except (PEError,UnicodeError) as exc:
            if label in exact_categories:
                require(isinstance(exc,PEError) and str(exc)==exact_categories[label],
                        "SELF_NEGATIVE_CATEGORY")
        else:raise PEError("SELF_NEGATIVE_"+label)
    return 4+len(reserved)+1+len(cases)
