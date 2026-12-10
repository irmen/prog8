%import textio
%import floatparse_tests
%zeropage basicsafe

main {
    sub start() {
        txt.lowercase()
        floatparse_tests.run_tests()
        repeat {
        }
    }
}
