# Single-host evaluation deployment

Use only for synthetic competition data. The public evaluation hook issues actor tokens and the competition uses a shared mock payment secret. No hosted AI key is required. Keep the server isolated from production.

## Before launching

Confirm the AWS console shows the Free account plan, enough credits and an end date after 31 January 2027. Check the current estimate for compute, IPv4, storage and transfer. Avoid paid upgrades. Monitor remaining credits throughout evaluation. An expired account can stop the service.

Use one fresh Free Tier eligible Ubuntu Server 24.04 LTS x86_64 EC2 instance, preferably t3.small with a 12 GiB encrypted gp3 root disk. Use a public subnet with public IPv4. Require IMDSv2. No IAM role is needed. Use an RSA .pem key and keep it private. Allow inbound TCP 22 only from your IP and 80 and 443 from the internet. Leave 8080 closed. Keep the same public IP and DNS throughout evaluation. A reboot normally retains the address, stopping and starting may change it. Check the cost and availability of a stable address before allocating one.

## Windows PowerShell

Run from the project root. Replace the example IP, key filename and domain. A free hostname such as a DuckDNS subdomain must already point at the server public IPv4. Remove any incorrect AAAA record. Confirm DNS resolution and verify the SSH host fingerprint against the instance console output.

```powershell
$ip = "203.0.113.10"
$key = "$HOME\Downloads\tomato.pem"
$domain = "your-chosen-host.duckdns.org"
Resolve-DnsName $domain -Type A
mvn verify
```

After BUILD SUCCESS, upload the tested JAR and script. Run these commands individually and stop on errors.

```powershell
scp -i "$key" target/tomato-1.0.jar deploy/install.sh "ubuntu@${ip}:/home/ubuntu/"
ssh -t -i "$key" "ubuntu@$ip" "sed -i 's/\r$//' install.sh && sudo bash install.sh $domain"
```

Enter the competition webhook secret from the brief at the hidden prompt on first install. The server generates a JWT key. Secrets stay in /etc/tomato/env with mode 600. The installer manages the entire Caddy configuration on this dedicated host. Caddy obtains HTTPS automatically if DNS and firewall settings permit.

## Verify

Open https://YOUR-HOST/docs in an incognito window. The API base URL is https://YOUR-HOST without /docs. Check the OpenAPI paths, actor creation and one paid delivery with live tracking. Run the HTTP checks against your own isolated deployment with WEBHOOK_SECRET set privately in the client environment. Do not use local.py for remote testing.

```powershell
$env:BASE = "https://$domain"
python simulate.py --test --timeout
```

Check that an existing order survives a service restart with the same JWT. Keep a SQLite-consistent backup outside the instance. Data in /var/lib/tomato survives service restarts, but termination can delete the root volume. Keep the instance running through the evaluation window.

For troubleshooting connect via SSH and run these on Ubuntu.

```sh
sudo systemctl status tomato caddy --no-pager
sudo journalctl -u tomato -u caddy -n 60 --no-pager
curl -fsS http://127.0.0.1:8080/v3/api-docs >/dev/null
```
