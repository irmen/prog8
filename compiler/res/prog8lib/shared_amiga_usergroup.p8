;; Auto-generated from usergroup_lib.sfd and usergroup_lib.i
;; Library base: _UserGroupBase  in prog8: sys.UserGroupBase
;; Bank: 103
;; Functions: 40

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
    extsub @bank 103   -36 = ug_SetupContextTags(str name @A0, long arg @A1) -> long @D0
    extsub @bank 103   -42 = ug_GetErr() -> long @D0
    extsub @bank 103   -48 = ug_StrError(long err @D1) -> str @D0
    extsub @bank 103   -54 = getuid() -> long @D0
    extsub @bank 103   -60 = geteuid() -> long @D0
    extsub @bank 103   -66 = setreuid(long real @D0, long effective @D1) -> long @D0
    extsub @bank 103   -72 = setuid(long uid @D0) -> long @D0
    extsub @bank 103   -78 = getgid() -> long @D0
    extsub @bank 103   -84 = getegid() -> long @D0
    extsub @bank 103   -90 = setregid(long real @D0, long effective @D1) -> long @D0
    extsub @bank 103   -96 = setgid(long gid @D0) -> long @D0
    extsub @bank 103   -102 = getgroups(long gidsetlen @D0, pointer gidset @A1) -> long @D0
    extsub @bank 103   -108 = setgroups(long gidsetlen @D0, pointer gidset @A1) -> long @D0
    extsub @bank 103   -114 = initgroups(str name @A1, long basegid @D0) -> long @D0
    extsub @bank 103   -120 = getpwnam(str login @A1) -> pointer @D0
    extsub @bank 103   -126 = getpwuid(long uid @D0) -> pointer @D0
    extsub @bank 103   -132 = setpwent()
    extsub @bank 103   -138 = getpwent() -> pointer @D0
    extsub @bank 103   -144 = endpwent()
    extsub @bank 103   -150 = getgrnam(str name @A1) -> pointer @D0
    extsub @bank 103   -156 = getgrgid(long gid @D0) -> pointer @D0
    extsub @bank 103   -162 = setgrent()
    extsub @bank 103   -168 = getgrent() -> pointer @D0
    extsub @bank 103   -174 = endgrent()
    extsub @bank 103   -180 = crypt(pointer key @A0, pointer set @A1) -> pointer @D0
    extsub @bank 103   -186 = ug_GetSalt(pointer user @A0, pointer buf @A1, long size @D0) -> pointer @D0
    extsub @bank 103   -192 = getpass(str prompt @A1) -> str @D0
    extsub @bank 103   -198 = umask(uword mask @D0) -> long @D0
    extsub @bank 103   -204 = getumask() -> long @D0
    extsub @bank 103   -210 = setsid() -> long @D0
    extsub @bank 103   -216 = getpgrp() -> long @D0
    extsub @bank 103   -222 = getlogin() -> str @D0
    extsub @bank 103   -228 = setlogin(str name @A1) -> long @D0
    extsub @bank 103   -234 = setutent()
    extsub @bank 103   -240 = getutent() -> pointer @D0
    extsub @bank 103   -246 = endutent()
    extsub @bank 103   -252 = getlastlog(long uid @D0) -> pointer @D0
    extsub @bank 103   -258 = setlastlog(long uid @D0, str name @A0, str host @A1) -> long @D0
    extsub @bank 103   -264 = getcredentials(^^exec.Task task @A0) -> pointer @D0
}
;; End of auto-generated usergroup_lib.sfd
