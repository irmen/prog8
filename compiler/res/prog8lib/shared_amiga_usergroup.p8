;; Auto-generated from usergroup_lib.sfd and usergroup_lib.i
;; Library base: _UserGroupBase  in prog8: sys.UserGroupBase
;; Bank: 103
;; Functions: 39

%import exec

usergroup {
    %option merge, no_symbol_prefixing

    sub openlib() -> bool {
        sys.UserGroupBase = exec.OpenLibrary("usergroup.library", 0)
        return sys.UserGroupBase!=0
    }

    sub closelib() {
        if sys.UserGroupBase!=0 {
            exec.CloseLibrary(sys.UserGroupBase)
            sys.UserGroupBase = 0
        }
    }

    extsub @bank 103   -30 = ug_SetupContextTagList(str name @A0, pointer tags @A1) -> long @D0
    extsub @bank 103   -36 = ug_GetErr() -> long @D0
    extsub @bank 103   -42 = ug_StrError(long err @D1) -> str @D0
    extsub @bank 103   -48 = getuid() -> long @D0
    extsub @bank 103   -54 = geteuid() -> long @D0
    extsub @bank 103   -60 = setreuid(long real @D0, long effective @D1) -> long @D0
    extsub @bank 103   -66 = setuid(long uid @D0) -> long @D0
    extsub @bank 103   -72 = getgid() -> long @D0
    extsub @bank 103   -78 = getegid() -> long @D0
    extsub @bank 103   -84 = setregid(long real @D0, long effective @D1) -> long @D0
    extsub @bank 103   -90 = setgid(long gid @D0) -> long @D0
    extsub @bank 103   -96 = getgroups(long gidsetlen @D0, pointer gidset @A1) -> long @D0
    extsub @bank 103   -102 = setgroups(long gidsetlen @D0, pointer gidset @A1) -> long @D0
    extsub @bank 103   -108 = initgroups(str name @A1, long basegid @D0) -> long @D0
    extsub @bank 103   -114 = getpwnam(str login @A1) -> pointer @D0
    extsub @bank 103   -120 = getpwuid(long uid @D0) -> pointer @D0
    extsub @bank 103   -126 = setpwent()
    extsub @bank 103   -132 = getpwent() -> pointer @D0
    extsub @bank 103   -138 = endpwent()
    extsub @bank 103   -144 = getgrnam(str name @A1) -> pointer @D0
    extsub @bank 103   -150 = getgrgid(long gid @D0) -> pointer @D0
    extsub @bank 103   -156 = setgrent()
    extsub @bank 103   -162 = getgrent() -> pointer @D0
    extsub @bank 103   -168 = endgrent()
    extsub @bank 103   -174 = crypt(pointer key @A0, pointer set @A1) -> pointer @D0
    extsub @bank 103   -180 = ug_GetSalt(pointer user @A0, pointer buf @A1, long size @D0) -> pointer @D0
    extsub @bank 103   -186 = getpass(str prompt @A1) -> str @D0
    extsub @bank 103   -192 = umask(uword mask @D0) -> long @D0
    extsub @bank 103   -198 = getumask() -> long @D0
    extsub @bank 103   -204 = setsid() -> long @D0
    extsub @bank 103   -210 = getpgrp() -> long @D0
    extsub @bank 103   -216 = getlogin() -> str @D0
    extsub @bank 103   -222 = setlogin(str name @A1) -> long @D0
    extsub @bank 103   -228 = setutent()
    extsub @bank 103   -234 = getutent() -> pointer @D0
    extsub @bank 103   -240 = endutent()
    extsub @bank 103   -246 = getlastlog(long uid @D0) -> pointer @D0
    extsub @bank 103   -252 = setlastlog(long uid @D0, str name @A0, str host @A1) -> long @D0
    extsub @bank 103   -258 = getcredentials(^^exec.Task task @A0) -> pointer @D0
}
;; End of auto-generated usergroup_lib.sfd
