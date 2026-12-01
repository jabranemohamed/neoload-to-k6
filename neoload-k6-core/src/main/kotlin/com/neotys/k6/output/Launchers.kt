package com.neotys.k6.output

/**
 * `run.sh` / `run.ps1` of an exported project: they load `config/proxy.env` (or the file given with
 * `--env-file`), turn it into `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` / `K6_INSECURE_SKIP_TLS_VERIFY`
 * exactly like [com.neotys.k6.config.EnvFile.proxyEnvironment], then run the tool. The proxy password
 * comes from `PROXY_PASSWORD` in the environment, or is asked (masked) when `PROXY_USER` is set.
 */
object Launchers {

    /** `k6`: `run.sh scripts/x.js` → `k6 run scripts/x.js`; `playwright`: `run.sh tests/x.spec.ts` → `npx playwright test tests/x.spec.ts`. */
    enum class Tool(val description: String, val example: String) {
        K6("k6", "scripts/<parcours>.js [options k6…]"),
        PLAYWRIGHT("Playwright", "tests/<parcours>.api.spec.ts [options playwright…]"),
    }

    fun sh(tool: Tool = Tool.K6): String {
        val run = when (tool) {
            Tool.K6 -> "exec \"\${K6_BINARY:-k6}\" run \"\$@\""
            Tool.PLAYWRIGHT -> "exec npx playwright test \"\$@\""
        }
        return """
            #!/bin/sh
            # Lance ${tool.description} avec la configuration de config/proxy.env (généré par neoload-to-k6).
            # Usage : ./run.sh [--env-file config/autre.env] ${tool.example}
            # Mot de passe du proxy : variable PROXY_PASSWORD, sinon demandé si PROXY_USER est renseigné.
            set -e
            cd "${'$'}(dirname "${'$'}0")"
            ENV_FILE=config/proxy.env
            if [ "${'$'}1" = "--env-file" ]; then ENV_FILE=${'$'}2; shift 2; fi
            if [ -f "${'$'}ENV_FILE" ]; then
              while IFS= read -r line || [ -n "${'$'}line" ]; do
                line=${'$'}(printf '%s' "${'$'}line" | sed 's/^[[:space:]]*//;s/[[:space:]]*${'$'}//')
                case "${'$'}line" in ''|'#'*) continue ;; esac
                key=${'$'}{line%%=*}; value=${'$'}{line#*=}
                value=${'$'}(printf '%s' "${'$'}value" | sed "s/^\"\(.*\)\"${'$'}/\1/;s/^'\(.*\)'${'$'}/\1/")
                case "${'$'}key" in
                  PROXY_URL) PROXY_URL=${'$'}value ;;
                  PROXY_USER) PROXY_USER=${'$'}value ;;
                  NO_PROXY) FILE_NO_PROXY=${'$'}value ;;
                  K6_INSECURE_SKIP_TLS_VERIFY) K6_INSECURE_SKIP_TLS_VERIFY=${'$'}value ;;
                esac
              done < "${'$'}ENV_FILE"
            fi
            urlencode() { printf '%s' "${'$'}1" | sed 's/%/%25/g;s/@/%40/g;s/:/%3A/g;s#/#%2F#g;s/#/%23/g;s/?/%3F/g;s/ /%20/g'; }
            if [ -n "${'$'}PROXY_URL" ]; then
              auth=
              if [ -n "${'$'}PROXY_USER" ]; then
                if [ -z "${'$'}PROXY_PASSWORD" ]; then
                  printf 'Mot de passe du proxy (%s) : ' "${'$'}PROXY_USER" >&2
                  stty -echo 2>/dev/null || true; read -r PROXY_PASSWORD; stty echo 2>/dev/null || true; echo >&2
                fi
                auth="${'$'}(urlencode "${'$'}PROXY_USER"):${'$'}(urlencode "${'$'}PROXY_PASSWORD")@"
              fi
              case "${'$'}PROXY_URL" in
                *://*) proxy=${'$'}(printf '%s' "${'$'}PROXY_URL" | sed "s#^\([a-zA-Z]*://\)#\1${'$'}auth#") ;;
                *) proxy="${'$'}auth${'$'}PROXY_URL" ;;
              esac
              export HTTP_PROXY="${'$'}proxy" HTTPS_PROXY="${'$'}proxy" http_proxy="${'$'}proxy" https_proxy="${'$'}proxy"
              echo "Proxy : ${'$'}PROXY_URL${'$'}{PROXY_USER:+ (${'$'}PROXY_USER)}" >&2
            fi
            # Without PROXY_URL, the proxy of the environment (if any) stays: its exclusions (NO_PROXY) stay too
            INHERITED_NO_PROXY=${'$'}{NO_PROXY:-${'$'}{no_proxy:-}}
            if [ -z "${'$'}PROXY_URL" ] && [ -n "${'$'}INHERITED_NO_PROXY" ]; then FILE_NO_PROXY="${'$'}{FILE_NO_PROXY:+${'$'}FILE_NO_PROXY,}${'$'}INHERITED_NO_PROXY"; fi
            if [ -n "${'$'}FILE_NO_PROXY" ]; then export NO_PROXY="${'$'}FILE_NO_PROXY" no_proxy="${'$'}FILE_NO_PROXY"; fi
            if [ "${'$'}K6_INSECURE_SKIP_TLS_VERIFY" = "true" ]; then export K6_INSECURE_SKIP_TLS_VERIFY=true; fi
            @@RUN@@
        """.trimIndent().replace("@@RUN@@", run) + "\n"
    }

    fun ps1(tool: Tool = Tool.K6): String {
        val run = when (tool) {
            Tool.K6 -> "\$k6 = if (\$env:K6_BINARY) { \$env:K6_BINARY } else { 'k6' }\n& \$k6 run @ToolArgs"
            Tool.PLAYWRIGHT -> "& npx playwright test @ToolArgs"
        }
        return """
            # Lance ${tool.description} avec la configuration de config\proxy.env (généré par neoload-to-k6).
            # Usage : .\run.ps1 [-EnvFile config\autre.env] ${tool.example}
            # Mot de passe du proxy : variable PROXY_PASSWORD, sinon demandé si PROXY_USER est renseigné.
            # No param() block: PowerShell would bind the arguments meant for the tool (a script path, --env/-e taken
            # as an abbreviation of -EnvFile). Only a leading "-EnvFile <file>" is read here, the rest goes to the tool.
            ${'$'}EnvFile = "config/proxy.env"
            ${'$'}ToolArgs = @(${'$'}args)
            if (${'$'}ToolArgs.Count -ge 2 -and ${'$'}ToolArgs[0] -eq '-EnvFile') { ${'$'}EnvFile = ${'$'}ToolArgs[1]; ${'$'}ToolArgs = @(${'$'}ToolArgs | Select-Object -Skip 2) }
            Set-Location ${'$'}PSScriptRoot
            ${'$'}vars = @{}
            if (Test-Path ${'$'}EnvFile) {
              foreach (${'$'}raw in Get-Content ${'$'}EnvFile -Encoding UTF8) {
                ${'$'}line = ${'$'}raw.Trim()
                if (${'$'}line -eq '' -or ${'$'}line.StartsWith('#') -or -not ${'$'}line.Contains('=')) { continue }
                ${'$'}k, ${'$'}v = ${'$'}line.Split('=', 2)
                ${'$'}vars[${'$'}k.Trim()] = ${'$'}v.Trim().Trim('"').Trim("'")
              }
            }
            function UrlEncode(${'$'}s) { return ${'$'}s.Replace('%','%25').Replace('@','%40').Replace(':','%3A').Replace('/','%2F').Replace('#','%23').Replace('?','%3F').Replace(' ','%20') }
            ${'$'}url = ${'$'}vars['PROXY_URL']
            if (${'$'}url) {
              ${'$'}auth = ''
              ${'$'}user = ${'$'}vars['PROXY_USER']
              if (${'$'}user) {
                ${'$'}pwd = ${'$'}env:PROXY_PASSWORD
                if (-not ${'$'}pwd) {
                  ${'$'}secure = Read-Host -AsSecureString "Mot de passe du proxy (${'$'}user)"
                  ${'$'}pwd = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR(${'$'}secure))
                }
                ${'$'}auth = (UrlEncode ${'$'}user) + ':' + (UrlEncode ${'$'}pwd) + '@'
              }
              ${'$'}proxy = if (${'$'}url -match '^([a-zA-Z]+://)(.*)${'$'}') { ${'$'}Matches[1] + ${'$'}auth + ${'$'}Matches[2] } else { ${'$'}auth + ${'$'}url }
              ${'$'}env:HTTP_PROXY = ${'$'}proxy; ${'$'}env:HTTPS_PROXY = ${'$'}proxy; ${'$'}env:http_proxy = ${'$'}proxy; ${'$'}env:https_proxy = ${'$'}proxy
              Write-Host "Proxy : ${'$'}url" -ForegroundColor DarkGray
            }
            # Without PROXY_URL, the proxy of the environment (if any) stays: its exclusions (NO_PROXY) stay too
            ${'$'}noProxy = ${'$'}vars['NO_PROXY']
            if (-not ${'$'}url -and ${'$'}env:NO_PROXY) {
              ${'$'}noProxy = ((@(${'$'}noProxy -split ',') + @(${'$'}env:NO_PROXY -split ',')) | ForEach-Object { ${'$'}_.Trim() } | Where-Object { ${'$'}_ } | Select-Object -Unique) -join ','
            }
            if (${'$'}noProxy) { ${'$'}env:NO_PROXY = ${'$'}noProxy; ${'$'}env:no_proxy = ${'$'}noProxy }
            if (${'$'}vars['K6_INSECURE_SKIP_TLS_VERIFY'] -eq 'true') { ${'$'}env:K6_INSECURE_SKIP_TLS_VERIFY = 'true' }
            @@RUN@@
            exit ${'$'}LASTEXITCODE
        """.trimIndent().replace("@@RUN@@", run).replace("\n", "\r\n") + "\r\n"
    }
}
