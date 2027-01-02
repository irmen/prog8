;; Auto-generated from socket_lib.sfd and socket_lib.i
;; Library base: _SocketBase  in prog8: sys.SocketBase
;; Bank: 102
;; Functions: 131

%import dos
%import exec
%import utility

sockets {
    %option merge, no_symbol_prefixing

    sub openlib() -> bool {
        sys.SocketBase = exec.OpenLibrary("bsdsocket.library", 0)
        return sys.SocketBase!=0
    }

    sub closelib() {
        if sys.SocketBase!=0 {
            exec.CloseLibrary(sys.SocketBase)
            sys.SocketBase = 0
        }
    }

    extsub @bank 102   -30 = socket(long domain @D0, long k_type @D1, long protocol @D2) -> long @D0
    extsub @bank 102   -36 = bind(long sock @D0, ^^sockaddr name @A0, long namelen @D1) -> long @D0
    extsub @bank 102   -42 = listen(long sock @D0, long backlog @D1) -> long @D0
    extsub @bank 102   -48 = accept(long sock @D0, ^^sockaddr addr @A0, pointer addrlen @A1) -> long @D0
    extsub @bank 102   -54 = connect(long sock @D0, ^^sockaddr name @A0, long namelen @D1) -> long @D0
    extsub @bank 102   -60 = sendto(long sock @D0, pointer buf @A0, long len @D1, long flags @D2, ^^sockaddr k_to @A1, long tolen @D3) -> long @D0
    extsub @bank 102   -66 = send(long sock @D0, pointer buf @A0, long len @D1, long flags @D2) -> long @D0
    extsub @bank 102   -72 = recvfrom(long sock @D0, pointer buf @A0, long len @D1, long flags @D2, ^^sockaddr addr @A1, pointer addrlen @A2) -> long @D0
    extsub @bank 102   -78 = recv(long sock @D0, pointer buf @A0, long len @D1, long flags @D2) -> long @D0
    extsub @bank 102   -84 = shutdown(long sock @D0, long how @D1) -> long @D0
    extsub @bank 102   -90 = setsockopt(long sock @D0, long level @D1, long optname @D2, pointer optval @A0, long optlen @D3) -> long @D0
    extsub @bank 102   -96 = getsockopt(long sock @D0, long level @D1, long optname @D2, pointer optval @A0, pointer optlen @A1) -> long @D0
    extsub @bank 102   -102 = getsockname(long sock @D0, ^^sockaddr name @A0, pointer namelen @A1) -> long @D0
    extsub @bank 102   -108 = getpeername(long sock @D0, ^^sockaddr name @A0, pointer namelen @A1) -> long @D0
    extsub @bank 102   -114 = IoctlSocket(long sock @D0, long req @D1, pointer argp @A0) -> long @D0
    extsub @bank 102   -120 = CloseSocket(long sock @D0) -> long @D0
    extsub @bank 102   -126 = WaitSelect(long nfds @D0, pointer read_fds @A0, pointer write_fds @A1, pointer except_fds @A2, pointer timeout @A3, pointer signals @D1) -> long @D0
    extsub @bank 102   -132 = SetSocketSignals(long int_mask @D0, long io_mask @D1, long urgent_mask @D2)
    extsub @bank 102   -138 = getdtablesize() -> long @D0
    extsub @bank 102   -144 = ObtainSocket(long id @D0, long domain @D1, long k_type @D2, long protocol @D3) -> long @D0
    extsub @bank 102   -150 = ReleaseSocket(long sock @D0, long id @D1) -> long @D0
    extsub @bank 102   -156 = ReleaseCopyOfSocket(long sock @D0, long id @D1) -> long @D0
    extsub @bank 102   -162 = Errno() -> long @D0
    extsub @bank 102   -168 = SetErrnoPtr(pointer errno_ptr @A0, long size @D0)
    extsub @bank 102   -174 = Inet_NtoA(long ip @D0) -> str @D0
    extsub @bank 102   -180 = inet_addr(str cp @A0) -> long @D0
    extsub @bank 102   -186 = Inet_LnaOf(long k_in @D0) -> long @D0
    extsub @bank 102   -192 = Inet_NetOf(long k_in @D0) -> long @D0
    extsub @bank 102   -198 = Inet_MakeAddr(long net @D0, long host @D1) -> long @D0
    extsub @bank 102   -204 = inet_network(str cp @A0) -> long @D0
    extsub @bank 102   -210 = gethostbyname(str name @A0) -> ^^hostent @D0
    extsub @bank 102   -216 = gethostbyaddr(str addr @A0, long len @D0, long k_type @D1) -> ^^hostent @D0
    extsub @bank 102   -222 = getnetbyname(str name @A0) -> pointer @D0
    extsub @bank 102   -228 = getnetbyaddr(long net @D0, long k_type @D1) -> pointer @D0
    extsub @bank 102   -234 = getservbyname(str name @A0, str proto @A1) -> ^^servent @D0
    extsub @bank 102   -240 = getservbyport(long port @D0, str proto @A0) -> ^^servent @D0
    extsub @bank 102   -246 = getprotobyname(str name @A0) -> ^^protoent @D0
    extsub @bank 102   -252 = getprotobynumber(long proto @D0) -> ^^protoent @D0
    extsub @bank 102   -258 = vsyslog(long pri @D0, str msg @A0, pointer args @A1)
    extsub @bank 102   -264 = syslog(long pri @D0, str msg @A0, long first_parameter @A1)
    extsub @bank 102   -270 = Dup2Socket(long old_socket @D0, long new_socket @D1) -> long @D0
    extsub @bank 102   -276 = sendmsg(long sock @D0, pointer msg @A0, long flags @D1) -> long @D0
    extsub @bank 102   -282 = recvmsg(long sock @D0, pointer msg @A0, long flags @D1) -> long @D0
    extsub @bank 102   -288 = gethostname(str name @A0, long namelen @D0) -> long @D0
    extsub @bank 102   -294 = gethostid() -> long @D0
    extsub @bank 102   -300 = SocketBaseTagList(pointer tags @A0) -> long @D0
    extsub @bank 102   -306 = SocketBaseTags(long first_tag @A0) -> long @D0
    extsub @bank 102   -312 = GetSocketEvents(pointer event_ptr @A0) -> long @D0
    extsub @bank 102   -318 = bpf_open(long channel @D0) -> long @D0
    extsub @bank 102   -324 = bpf_close(long channel @D0) -> long @D0
    extsub @bank 102   -330 = bpf_read(long channel @D0, pointer buffer @A0, long len @D1) -> long @D0
    extsub @bank 102   -336 = bpf_write(long channel @D0, pointer buffer @A0, long len @D1) -> long @D0
    extsub @bank 102   -342 = bpf_set_notify_mask(long channel @D1, long signal_mask @D0) -> long @D0
    extsub @bank 102   -348 = bpf_set_interrupt_mask(long channel @D0, long signal_mask @D1) -> long @D0
    extsub @bank 102   -354 = bpf_ioctl(long channel @D0, long command @D1, pointer buffer @A0) -> long @D0
    extsub @bank 102   -360 = bpf_data_waiting(long channel @D0) -> long @D0
    extsub @bank 102   -366 = AddRouteTagList(pointer tags @A0) -> long @D0
    extsub @bank 102   -372 = AddRouteTags(long first_tag @A0) -> long @D0
    extsub @bank 102   -378 = DeleteRouteTagList(pointer tags @A0) -> long @D0
    extsub @bank 102   -384 = DeleteRouteTags(long first_tag @A0) -> long @D0
    extsub @bank 102   -390 = ChangeRouteTagList(pointer tags @A0) -> long @D0
    extsub @bank 102   -396 = ChangeRouteTags(long first_tag @A0) -> long @D0
    extsub @bank 102   -402 = FreeRouteInfo(pointer buf @A0)
    extsub @bank 102   -408 = GetRouteInfo(long address_family @D0, long flags @D1) -> pointer @D0
    extsub @bank 102   -414 = AddInterfaceTagList(str interface_name @A0, str device_name @A1, long unit @D0, pointer tags @A2) -> long @D0
    extsub @bank 102   -420 = AddInterfaceTags(str interface_name @A0, str device_name @A1, long unit @D0, long first_tag @A2) -> long @D0
    extsub @bank 102   -426 = ConfigureInterfaceTagList(str interface_name @A0, pointer tags @A1) -> long @D0
    extsub @bank 102   -432 = ConfigureInterfaceTags(str interface_name @A0, long first_tag @A1) -> long @D0
    extsub @bank 102   -438 = ReleaseInterfaceList(^^exec.List list @A0)
    extsub @bank 102   -444 = ObtainInterfaceList() -> ^^exec.List @D0
    extsub @bank 102   -450 = QueryInterfaceTagList(str interface_name @A0, pointer tags @A1) -> long @D0
    extsub @bank 102   -456 = QueryInterfaceTags(str interface_name @A0, long first_tag @A1) -> long @D0
    extsub @bank 102   -462 = CreateAddrAllocMessageA(long version @D0, long protocol @D1, str interface_name @A0, pointer result_ptr @A1, pointer tags @A2) -> long @D0
    extsub @bank 102   -468 = CreateAddrAllocMessage(long version @D0, long protocol @D1, str interface_name @A0, pointer result_ptr @A1, long first_tag @A2) -> long @D0
    extsub @bank 102   -474 = DeleteAddrAllocMessage(pointer aam @A0)
    extsub @bank 102   -480 = BeginInterfaceConfig(pointer message @A0)
    extsub @bank 102   -486 = AbortInterfaceConfig(pointer message @A0)
    extsub @bank 102   -492 = AddNetMonitorHookTagList(long k_type @D0, ^^utility.Hook hook @A0, pointer tags @A1) -> long @D0
    extsub @bank 102   -498 = AddNetMonitorHookTags(long k_type @D0, ^^utility.Hook hook @A0, long first_tag @A1) -> long @D0
    extsub @bank 102   -504 = RemoveNetMonitorHook(^^utility.Hook hook @A0)
    extsub @bank 102   -510 = GetNetworkStatistics(long k_type @D0, long version @D1, pointer destination @A0, long size @D2) -> long @D0
    extsub @bank 102   -516 = AddDomainNameServer(str address @A0) -> long @D0
    extsub @bank 102   -522 = RemoveDomainNameServer(str address @A0) -> long @D0
    extsub @bank 102   -528 = ReleaseDomainNameServerList(^^exec.List list @A0)
    extsub @bank 102   -534 = ObtainDomainNameServerList() -> ^^exec.List @D0
    extsub @bank 102   -540 = setnetent(long stay_open @D0)
    extsub @bank 102   -546 = endnetent()
    extsub @bank 102   -552 = getnetent() -> pointer @D0
    extsub @bank 102   -558 = setprotoent(long stay_open @D0)
    extsub @bank 102   -564 = endprotoent()
    extsub @bank 102   -570 = getprotoent() -> ^^protoent @D0
    extsub @bank 102   -576 = setservent(long stay_open @D0)
    extsub @bank 102   -582 = endservent()
    extsub @bank 102   -588 = getservent() -> ^^servent @D0
    extsub @bank 102   -594 = inet_aton(str cp @A0, ^^in_addr addr @A1) -> long @D0
    extsub @bank 102   -600 = inet_ntop(long af @D0, pointer src @A0, str dst @A1, long size @D1) -> str @D0
    extsub @bank 102   -606 = inet_pton(long af @D0, str src @A0, pointer dst @A1) -> long @D0
    extsub @bank 102   -612 = In_LocalAddr(long address @D0) -> long @D0
    extsub @bank 102   -618 = In_CanForward(long address @D0) -> long @D0
    extsub @bank 102   -624 = mbuf_copym(pointer m @A0, long off @D0, long len @D1) -> pointer @D0
    extsub @bank 102   -630 = mbuf_copyback(pointer m @A0, long off @D0, long len @D1, pointer cp @A1) -> long @D0
    extsub @bank 102   -636 = mbuf_copydata(pointer m @A0, long off @D0, long len @D1, pointer cp @A1) -> long @D0
    extsub @bank 102   -642 = mbuf_free(pointer m @A0) -> pointer @D0
    extsub @bank 102   -648 = mbuf_freem(pointer m @A0)
    extsub @bank 102   -654 = mbuf_get() -> pointer @D0
    extsub @bank 102   -660 = mbuf_gethdr() -> pointer @D0
    extsub @bank 102   -666 = mbuf_prepend(pointer m @A0, long len @D0) -> pointer @D0
    extsub @bank 102   -672 = mbuf_cat(pointer m @A0, pointer n @A1) -> long @D0
    extsub @bank 102   -678 = mbuf_adj(pointer mp @A0, long req_len @D0) -> long @D0
    extsub @bank 102   -684 = mbuf_pullup(pointer m @A0, long len @D0) -> pointer @D0
    extsub @bank 102   -690 = ProcessIsServer(^^dos.Process pr @A0) -> bool @D0
    extsub @bank 102   -696 = ObtainServerSocket() -> long @D0
    extsub @bank 102   -702 = GetDefaultDomainName(str buffer @A0, long buffer_size @D0) -> bool @D0
    extsub @bank 102   -708 = SetDefaultDomainName(str buffer @A0)
    extsub @bank 102   -714 = ObtainRoadshowData(long access @D0) -> ^^exec.List @D0
    extsub @bank 102   -720 = ReleaseRoadshowData(^^exec.List list @A0)
    extsub @bank 102   -726 = ChangeRoadshowData(^^exec.List list @A0, str name @A1, long length @D0, pointer data @A2) -> bool @D0
    extsub @bank 102   -732 = RemoveInterface(str interface_name @A0, long force @D0) -> long @D0
    extsub @bank 102   -738 = gethostbyname_r(str name @A0, ^^hostent hp @A1, pointer buf @A2, long buflen @D0, pointer he @A3) -> ^^hostent @D0
    extsub @bank 102   -744 = gethostbyaddr_r(str addr @A0, long len @D0, long k_type @D1, ^^hostent hp @A1, pointer buf @A2, long buflen @D2, pointer he @A3) -> ^^hostent @D0
    extsub @bank 102   -750 = ipf_open(long channel @D0) -> long @D0
    extsub @bank 102   -756 = ipf_close(long channel @D0) -> long @D0
    extsub @bank 102   -762 = ipf_ioctl(long channel @D0, long command @D1, pointer buffer @A0) -> long @D0
    extsub @bank 102   -768 = ipf_log_read(long channel @D0, pointer buffer @A0, long len @D1) -> long @D0
    extsub @bank 102   -774 = ipf_log_data_waiting(long channel @D0) -> long @D0
    extsub @bank 102   -780 = ipf_set_notify_mask(long channel @D0, long mask @D1) -> long @D0
    extsub @bank 102   -786 = ipf_set_interrupt_mask(long channel @D0, long mask @D1) -> long @D0
    extsub @bank 102   -792 = freeaddrinfo(^^addrinfo ai @A0)
    extsub @bank 102   -798 = getaddrinfo(str hostname @A0, str servname @A1, ^^addrinfo hints @A2, pointer res @A3) -> long @D0
    extsub @bank 102   -804 = gai_strerror(long errnum @A0) -> str @D0
    extsub @bank 102   -810 = getnameinfo(^^sockaddr sa @A0, long salen @D0, str host @A1, long hostlen @D1, str serv @A2, long servlen @D2, long flags @D3) -> long @D0

    ; ---- struct definitions ----

    struct addrinfo {  ; total size: 32
        pointer Flags  ; 0
        pointer Family  ; 4
        pointer Socktype  ; 8
        pointer Protocol  ; 12
        pointer Addrlen  ; 16
        ^^sockaddr Addr  ; 20
        str Canonname  ; 24
        ^^addrinfo Next  ; 28
    }

    struct hostent {  ; total size: 20
        str Name  ; 0
        pointer Aliases  ; 4
        pointer Addrtype  ; 8
        pointer Length  ; 12
        pointer Addr_list  ; 16
    }

    struct in_addr {  ; total size: 4
        pointer Addr  ; 0
    }

    struct protoent {  ; total size: 12
        str Name  ; 0
        pointer Aliases  ; 4
        pointer Proto  ; 8
    }

    struct servent {  ; total size: 16
        str Name  ; 0
        pointer Aliases  ; 4
        pointer Port  ; 8
        pointer Proto  ; 12
    }

    struct sockaddr {  ; total size: 16
        ubyte Len  ; 0
        ubyte Family  ; 1
        ubyte[14] Data  ; 2
    }

    struct sockaddr_in {  ; total size: 18
        ubyte Len  ; 0
        ubyte Family  ; 1
        pointer Port  ; 2
        pointer Addr  ; 6
        ubyte[8] Zero  ; 10
    }
    ; ---- hand-maintained constants (no .i file available) ----
    const AF_INET = 2
    const SOCK_STREAM = 1
    const SOCK_DGRAM = 2
    const SOCK_RAW = 3
    const IPPROTO_ICMP = 1
    const IPPROTO_TCP = 6
    const IPPROTO_UDP = 17
    const SOL_SOCKET = $ffff
    const SO_REUSEADDR = 4
    const SO_KEEPALIVE = 8
    const SO_BROADCAST = 32
    const ICMP_ECHOREPLY = 0
    const ICMP_DEST_UNREACH = 3
    const ICMP_SOURCE_QUENCH = 4
    const ICMP_REDIRECT = 5
    const ICMP_ECHO = 8
    const ICMP_ROUTER_ADVERTISEMENT = 9
    const ICMP_ROUTER_SOLICITATION = 10
    const ICMP_TIME_EXCEEDED = 11
    const ICMP_PARAM_PROBLEM = 12
    const ICMP_TIMESTAMP = 13
    const ICMP_TIMESTAMPREPLY = 14
    const ICMP_INFO_REQUEST = 15
    const ICMP_INFO_REPLY = 16
    const ICMP_ADDRESS_MASK_REQUEST = 17
    const ICMP_ADDRESS_MASK_REPLY = 18

}
;; End of auto-generated socket_lib.sfd
