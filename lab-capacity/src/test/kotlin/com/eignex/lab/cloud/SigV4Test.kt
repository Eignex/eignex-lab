package com.eignex.lab.cloud

import com.eignex.lab.cloud.aws.SigV4
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals

/** The shared SigV4 steps against AWS's published IAM `ListUsers` example. */
class SigV4Test {
    // The AWS General Reference's Signature Version 4 walkthrough: IAM ListUsers in us-east-1 at 2015-08-30T12:36:00Z.
    private val secret = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"
    private val canonicalRequest = listOf("GET", "/", "Action=ListUsers&Version=2010-05-08",
        "content-type:application/x-www-form-urlencoded; charset=utf-8\nhost:iam.amazonaws.com\nx-amz-date:20150830T123600Z\n",
        "content-type;host;x-amz-date", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855").joinToString("\n")

    @Test fun `the signing key, canonical request hash and signature match AWS's example`() {
        assertEquals("c4afb1cc5771d871763a393e44b703571b55cc28424d1a5e86da6ed3c154a4b9",
            HexFormat.of().formatHex(SigV4.signingKey(secret, "20150830", "us-east-1", "iam")))
        assertEquals("f536975d06c0309214f805bb90ccff089219ecd68b2577efef23edd43b7e1a59", SigV4.sha256Hex(canonicalRequest.toByteArray()))
        assertEquals("20150830/us-east-1/iam/aws4_request", SigV4.scope("20150830T123600Z", "us-east-1", "iam"))
        assertEquals("5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7",
            SigV4.signature(secret, "20150830T123600Z", "us-east-1", "iam", canonicalRequest))
    }

    @Test fun `encoding keeps only RFC 3986 unreserved characters, and slashes when asked`() {
        assertEquals("a%20b%2Bc~%C3%BC%2Fd", SigV4.encode("a b+c~ü/d"))
        assertEquals("a%20b%2Bc~%C3%BC/d", SigV4.encode("a b+c~ü/d", slash = true))
    }
}
