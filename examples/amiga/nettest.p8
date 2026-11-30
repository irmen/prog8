; Example: DNS lookup + ICMP ping using bsdsocket.library
%import sockets
%import exec
%import textio

main {
    sub start() {
        sys.SocketBase = exec.OpenLibrary("bsdsocket.library", 0)
        if sys.SocketBase == 0 {
            txt.print("bsdsocket.library not available\n")
            return
        }

        ; --- DNS lookup of www.google.com ---
        txt.print("Resolving www.google.com...\n")
        ^^sockets.hostent he = sockets.gethostbyname("www.google.com")
        if he == 0 {
            txt.print("gethostbyname failed\n")
        } else {
            txt.print("Official name: ")
            txt.print(he.Name)
            txt.print("\n")
            ; Addr_list is a NULL-terminated array of pointer-to-in_addr
            pointer addrlist = he.Addr_list
            uword i = 0
            repeat {
                pointer a = peekl(addrlist + (i as long) * 4)
                if a == 0 break
                ^^sockets.in_addr ia = a as ^^sockets.in_addr
                long ip = ia.Addr   ; network byte order; on Amiga (big-endian) == host order
                txt.print("  IP: ")
                txt.print(sockets.Inet_NtoA(ip))
                txt.print("\n")
                i++
            }
        }

        ; --- ICMP ping to 8.8.8.8 ---
        txt.print("\nPinging 8.8.8.8...\n")
        long sock = sockets.socket(sockets.AF_INET, sockets.SOCK_RAW, sockets.IPPROTO_ICMP)
        if sock < 0 {
            txt.print("raw socket not available (need privileges/stack)\n")
        } else {
            ; build ICMP echo request
            ubyte[64] @shared pkt
            pkt[0] = sockets.ICMP_ECHO   ; type echo
            pkt[1] = 0   ; code
            pkt[2] = 0   ; checksum hi
            pkt[3] = 0   ; checksum lo
            pkt[4] = 0   ; id hi
            pkt[5] = 1   ; id lo
            pkt[6] = 0   ; seq hi
            pkt[7] = 1   ; seq lo
            uword k
            for k in 8 to 63 {
                pkt[k] = k as ubyte
            }
            ; checksum
            uword csum = 0
            uword j
            for j in 0 to 31 {
                uword w = (pkt[j*2] as uword) << 8 | (pkt[j*2+1] as uword)
                csum += w
            }
            csum = ~csum
            pkt[2] = (csum >> 8) as ubyte
            pkt[3] = csum as ubyte

            ; sockaddr_in for 8.8.8.8 (big-endian: no byte swapping needed)
            ^^sockets.sockaddr_in dst
            dst.Family = sockets.AF_INET as ubyte
            dst.Port = 0
            dst.Addr = $08080808   ; 8.8.8.8
            ; (sin_zero already zero from stack? ensure)
            ; send
            long sent = sockets.sendto(sock, &pkt[0], 64, 0, dst as pointer, 16)
            txt.print("sent ")
            txt.print_l(sent)
            txt.print(" bytes\n")

            ; receive reply
            ubyte[128] @shared reply
            ^^sockets.sockaddr_in src
            long @shared fromlen = 16
            long n = sockets.recvfrom(sock, &reply[0], 128, 0, src as pointer, &fromlen)
            if n < 0 {
                txt.print("no reply / timeout\n")
            } else {
                txt.print("received ")
                txt.print_l(n)
                txt.print(" bytes from ")
                txt.print(sockets.Inet_NtoA(src.Addr))
                txt.print("\n")
            }
            void sockets.CloseSocket(sock)
        }

        exec.CloseLibrary(sys.SocketBase)
    }
}