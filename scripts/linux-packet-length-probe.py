"""Real Linux AF_PACKET probe: BPF truncation vs MSG_TRUNC and AUXDATA.
Loopback UDP traffic is generated here; no vehicle or external network is used.
"""
import ctypes, json, os, platform, socket, struct, time, datetime

SOL_PACKET, PACKET_AUXDATA, SO_ATTACH_FILTER = 263, 8, 26
class Filter(ctypes.Structure):
    _fields_ = [('code',ctypes.c_ushort),('jt',ctypes.c_ubyte),('jf',ctypes.c_ubyte),('k',ctypes.c_uint)]
class Program(ctypes.Structure):
    _fields_ = [('length',ctypes.c_ushort),('filters',ctypes.POINTER(Filter))]
libc=ctypes.CDLL(None,use_errno=True)
payload=b'CARPLAY-DIAGNOSTIC-LOCAL-PROBE:'+b'x'*1000
def probe(snaplen):
    with socket.socket(socket.AF_PACKET,socket.SOCK_DGRAM,socket.htons(0x0800)) as capture, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as receiver, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as sender:
        capture.bind(('lo',0))
        capture.setsockopt(SOL_PACKET,PACKET_AUXDATA,1)
        filters=(Filter*1)(Filter(0x06,0,0,snaplen))
        program=Program(1,filters)
        if libc.setsockopt(capture.fileno(),socket.SOL_SOCKET,SO_ATTACH_FILTER,ctypes.byref(program),ctypes.sizeof(program)) != 0:
            raise OSError(ctypes.get_errno(),'SO_ATTACH_FILTER')
        receiver.bind(('127.0.0.1',0));port=receiver.getsockname()[1]
        sender.sendto(payload,('127.0.0.1',port))
        deadline=time.monotonic()+2
        capture.settimeout(0.5)
        while time.monotonic()<deadline:
            buf=bytearray(192)
            n, ancillary, flags, address=capture.recvmsg_into([buf],256,socket.MSG_TRUNC)
            copied=min(n,len(buf))
            if copied<28 or buf[0]>>4 !=4 or buf[9]!=17:
                continue
            ihl=(buf[0]&15)*4
            if copied<ihl+8 or struct.unpack_from('!H',buf,ihl+2)[0]!=port:
                continue
            aux=next((struct.unpack_from('=IIIHHHH',data) for level,kind,data in ancillary if level==SOL_PACKET and kind==PACKET_AUXDATA and len(data)>=20),None)
            if aux is None:raise AssertionError('AUXDATA missing')
            declared=struct.unpack_from('!H',buf,2)[0]
            return {'filter_return':snaplen,'recvmsg_nbytes':n,'iov_capacity':len(buf),'actual_copied':copied,'aux_origlen':aux[1],'aux_snaplen':aux[2],'ip_declared_length':declared,'expected_ip_length':20+8+len(payload)}
        raise AssertionError('probe packet not observed')
rows=[probe(192),probe(65535)]
assert rows[0]['recvmsg_nbytes']==192
assert rows[0]['aux_origlen']==rows[0]['ip_declared_length']==rows[0]['expected_ip_length']>192
assert rows[1]['recvmsg_nbytes']==rows[1]['aux_origlen']==rows[1]['expected_ip_length']>192
print(json.dumps({'status':'PASS','observed_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'kernel':platform.release(),'uid':os.getuid(),'scope':'real Linux AF_PACKET loopback syscall semantics; not Android/API18/native C integration or vehicle acceptance','cases':rows}))

