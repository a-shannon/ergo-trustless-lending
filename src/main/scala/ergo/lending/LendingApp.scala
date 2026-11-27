package ergo.lending

import scorex.crypto.hash.Blake2b256
import scorex.util.encode.Base16
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

/**
  * CLI for `ergo-trustless-lending`:
  *   - `demo`: compiles both Sigma v6 lending & flash-loan contracts and prints mainnet P2S addresses.
  *   - `node-parity <nodeBaseUrl>`: verifies 2/2 byte-for-byte parity against an official Ergo v6 reference node.
  */
object LendingApp {

  def main(args: Array[String]): Unit = {
    args.headOption.getOrElse("demo").toLowerCase match {
      case "demo"        => runDemo()
      case "node-parity" => runNodeParity(args.drop(1))
      case other =>
        System.err.println(s"Unknown command: $other (expected demo | node-parity <url>)")
        sys.exit(1)
    }
  }

  private def runDemo(): Unit = {
    println("===========================================================================================")
    println("  ERGO TRUSTLESS LENDING — OVER-COLLATERALIZED LOANS & ATOMIC FLASH LOANS (Sigma v6)")
    println("===========================================================================================")
    val debtTok   = Blake2b256.hash("SIGUSD_DEBT_TOKEN_V1".getBytes("UTF-8"))
    val oracleNft = Blake2b256.hash("ERG_USD_ORACLE_NFT_V1".getBytes("UTF-8"))
    val poolNft   = Blake2b256.hash("ATOMIC_FLASH_POOL_NFT_V1".getBytes("UTF-8"))

    val (loanTree, loanBytes)   = LendingContracts.compileV6(LendingContracts.CollateralLoanVaultScript, LendingContracts.loanEnv(debtTok, oracleNft))
    val (flashTree, flashBytes) = LendingContracts.compileV6(LendingContracts.AtomicFlashLoanPoolScript, LendingContracts.flashEnv(poolNft))
    println(f"  [CollateralLoanVault ] ErgoTree = ${loanBytes.length}%4d B | Mainnet P2S: ${LendingContracts.p2sAddress(loanTree, mainnet = true).take(28)}...")
    println(f"  [AtomicFlashLoanPool ] ErgoTree = ${flashBytes.length}%4d B | Mainnet P2S: ${LendingContracts.p2sAddress(flashTree, mainnet = true).take(28)}...")
  }

  private def jsonString(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\""

  private def runNodeParity(args: Array[String]): Unit = {
    val nodeUrl = args.headOption.getOrElse("http://127.0.0.1:9052").stripSuffix("/")
    val dHex    = Base16.encode(Blake2b256.hash("SIGUSD_DEBT_TOKEN_V1".getBytes("UTF-8")))
    val oHex    = Base16.encode(Blake2b256.hash("ERG_USD_ORACLE_NFT_V1".getBytes("UTF-8")))
    val pHex    = Base16.encode(Blake2b256.hash("ATOMIC_FLASH_POOL_NFT_V1".getBytes("UTF-8")))

    val loanSrc =
      s"""{
         |  val debtTokenId   = fromBase16("$dHex")
         |  val oracleNftId   = fromBase16("$oHex")
         |  val blocksPerYear = 262800L
         |${LendingContracts.CollateralLoanVaultScript.stripPrefix("{")}""".stripMargin

    val flashSrc =
      s"""{
         |  val poolNftId = fromBase16("$pHex")
         |${LendingContracts.AtomicFlashLoanPoolScript.stripPrefix("{")}""".stripMargin

    val contracts = Seq("CollateralLoanVault" -> loanSrc, "AtomicFlashLoanPool" -> flashSrc)
    val client    = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    contracts.foreach { case (name, src) =>
      val (localTree, localBytes) = LendingContracts.compileV6(src)
      val localHex                = Base16.encode(localBytes)
      val localAddr               = LendingContracts.p2sAddress(localTree, mainnet = false)

      val req1 = HttpRequest
        .newBuilder(URI.create(s"$nodeUrl/script/p2sAddress"))
        .timeout(Duration.ofSeconds(10))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(s"""{"source": ${jsonString(src)}, "treeVersion": 3}"""))
        .build()
      val res1 = client.send(req1, HttpResponse.BodyHandlers.ofString())
      require(res1.statusCode() == 200, s"/script/p2sAddress HTTP ${res1.statusCode()}: ${res1.body()}")
      val nodeAddr = """"address"\s*:\s*"([^"]+)"""".r.findFirstMatchIn(res1.body()).get.group(1)

      val req2 = HttpRequest.newBuilder(URI.create(s"$nodeUrl/script/addressToTree/$nodeAddr")).GET().build()
      val res2 = client.send(req2, HttpResponse.BodyHandlers.ofString())
      require(res2.statusCode() == 200, s"/script/addressToTree HTTP ${res2.statusCode()}: ${res2.body()}")
      val nodeTreeHex = """"tree"\s*:\s*"([0-9a-fA-F]+)"""".r.findFirstMatchIn(res2.body()).get.group(1)

      val exact = nodeTreeHex.equalsIgnoreCase(localHex) && nodeAddr == localAddr
      println(f"  [$name%-22s] exactByteMatch=$exact%-5s | bytes=${localBytes.length}%4d | testnetP2S=${nodeAddr.take(24)}...")
      require(exact, s"Parity mismatch for $name!")
    }
    println("ALL 2/2 TRUSTLESS LENDING CONTRACTS VERIFIED 100% BYTE-FOR-BYTE AGAINST OFFICIAL ERGO v6 REFERENCE NODE!")
  }
}
