# Exercises the floci-oci emulator through the real oracle/oci provider:
# Identity (users, groups, memberships, policies), Object Storage
# (namespace data source, bucket, object), Networking (VCN) and the services built on it.

data "oci_objectstorage_namespace" "ns" {
  compartment_id = var.tenancy_ocid
}

resource "oci_identity_user" "tf_user" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-user"
  description    = "Created by the terraform compatibility suite"
  email          = "tf-compat@example.com"
}

resource "oci_identity_group" "tf_group" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-group"
  description    = "Created by the terraform compatibility suite"
}

resource "oci_identity_user_group_membership" "tf_membership" {
  user_id  = oci_identity_user.tf_user.id
  group_id = oci_identity_group.tf_group.id
}

resource "oci_identity_api_key" "tf_api_key" {
  user_id   = oci_identity_user.tf_user.id
  key_value = <<-EOT
    -----BEGIN PUBLIC KEY-----
    MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAqmswy49RvVuMjNRWJxcS
    MTq64YSbd053nhblbqk27iG3wq4f2JiqnjdBChJoksFkei7kX/nMC7Efw2O6iIZC
    OgLDYYGgmGQ7A08mPSYdgBd98iX+P3clyg9Ytf6QUDQf5wC4Zhco6jSFmLiBm128
    R1BrYDCoQj99aBY1M6/zkymfwpF0YmdurFM51mj40IE27vpVfD+WnKUr6pwb7fWZ
    Inj9EOkDSytO+gA6btaxkvJraRV4QffR8T02GCKZDKaw2Bkltou3Mxj9gZN6+C9p
    sZfOpm70g1ZHH/tfXLGGmVecNGLegBvxieuR/7Vujdml5sPgHmvW6tJHrxd0Zi7w
    rQIDAQAB
    -----END PUBLIC KEY-----
  EOT
}

data "oci_identity_api_keys" "tf_api_keys" {
  user_id    = oci_identity_user.tf_user.id
  depends_on = [oci_identity_api_key.tf_api_key]
}

output "api_key_fingerprint" {
  value = oci_identity_api_key.tf_api_key.fingerprint
}

output "api_keys_listed" {
  value = length(data.oci_identity_api_keys.tf_api_keys.api_keys)
}

resource "oci_identity_auth_token" "tf_auth_token" {
  user_id     = oci_identity_user.tf_user.id
  description = "Created by the terraform compatibility suite"
}

data "oci_identity_auth_tokens" "tf_auth_tokens" {
  user_id    = oci_identity_user.tf_user.id
  depends_on = [oci_identity_auth_token.tf_auth_token]
}

output "auth_token_state" {
  value = oci_identity_auth_token.tf_auth_token.state
}

output "auth_tokens_listed" {
  value = length(data.oci_identity_auth_tokens.tf_auth_tokens.tokens)
}

resource "oci_identity_policy" "tf_policy" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-policy"
  description    = "Created by the terraform compatibility suite"
  statements = [
    "Allow group tf-compat-group to read all-resources in tenancy",
  ]
}

resource "oci_objectstorage_bucket" "tf_bucket" {
  compartment_id = var.tenancy_ocid
  namespace      = data.oci_objectstorage_namespace.ns.namespace
  name           = "tf-compat-bucket"
  versioning     = "Enabled"

  object_events_enabled = true
}

resource "oci_objectstorage_object" "tf_object" {
  namespace   = data.oci_objectstorage_namespace.ns.namespace
  bucket      = oci_objectstorage_bucket.tf_bucket.name
  object      = "terraform/hello.txt"
  content     = "hello from terraform"
  content_type = "text/plain"
  # The bucket is versioned: destroy must remove every version for the bucket delete to succeed.
  delete_all_object_versions = true
}

resource "oci_objectstorage_object_lifecycle_policy" "tf_lifecycle" {
  namespace = data.oci_objectstorage_namespace.ns.namespace
  bucket    = oci_objectstorage_bucket.tf_bucket.name

  # Long ages and a prefix no other resource writes under, so the policy never removes tf_object.
  rules {
    name        = "tf-compat-delete-tmp"
    action      = "DELETE"
    is_enabled  = true
    time_amount = 30
    time_unit   = "DAYS"
    target      = "objects"

    object_name_filter {
      inclusion_prefixes = ["tf-compat-tmp/"]
      exclusion_patterns = ["*.keep"]
    }
  }

  rules {
    name        = "tf-compat-abort-uploads"
    action      = "ABORT"
    is_enabled  = false
    time_amount = 7
    time_unit   = "DAYS"
    target      = "multipart-uploads"
  }
}

output "namespace" {
  value = data.oci_objectstorage_namespace.ns.namespace
}

output "user_id" {
  value = oci_identity_user.tf_user.id
}

output "user_state" {
  value = oci_identity_user.tf_user.state
}

output "bucket_name" {
  value = oci_objectstorage_bucket.tf_bucket.name
}

output "object_md5" {
  value = oci_objectstorage_object.tf_object.content_md5
}

output "bucket_versioning" {
  value = oci_objectstorage_bucket.tf_bucket.versioning
}

output "object_version_id" {
  value = oci_objectstorage_object.tf_object.version_id
}

# ── Queue (work-request driven control plane) ────────────────────────────────

resource "oci_queue_queue" "tf_queue" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-queue"

  retention_in_seconds  = 3600
  visibility_in_seconds = 30
}

# ── KMS vault + key (endpoint indirection) ───────────────────────────────────

resource "oci_kms_vault" "tf_vault" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-vault"
  vault_type     = "DEFAULT"
}

resource "oci_kms_key" "tf_key" {
  compartment_id      = var.tenancy_ocid
  display_name        = "tf-compat-key"
  management_endpoint = oci_kms_vault.tf_vault.management_endpoint

  key_shape {
    algorithm = "AES"
    length    = 32
  }
}

# ── Vault secret ─────────────────────────────────────────────────────────────

resource "oci_vault_secret" "tf_secret" {
  compartment_id = var.tenancy_ocid
  vault_id       = oci_kms_vault.tf_vault.id
  key_id         = oci_kms_key.tf_key.id
  secret_name    = "tf-compat-secret"

  secret_content {
    content_type = "BASE64"
    content      = base64encode("terraform secret payload")
  }
}

# ── Streaming (dual body + work-request create) ──────────────────────────────

resource "oci_streaming_stream" "tf_stream" {
  name               = "tf-compat-stream"
  partitions         = 2
  compartment_id     = var.tenancy_ocid
  retention_in_hours = 24
}

resource "oci_streaming_stream_pool" "tf_stream_pool" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-stream-pool"

  kafka_settings {
    num_partitions = 2
  }
}

resource "oci_streaming_stream" "tf_pool_stream" {
  name           = "tf-compat-pool-stream"
  partitions     = 1
  stream_pool_id = oci_streaming_stream_pool.tf_stream_pool.id
}

# ── Events ──────────────────────────────────────────────────────────────────

resource "oci_events_rule" "tf_rule" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-rule"
  is_enabled     = true
  condition = jsonencode({
    eventType = ["com.oraclecloud.objectstorage.createobject"]
    data = {
      additionalDetails = {
        bucketName = "tf-compat-bucket"
      }
    }
  })

  actions {
    action {
      action_type = "OSS"
      is_enabled  = true
      stream_id   = oci_streaming_stream.tf_stream.id
    }
  }
}

output "rule_state" {
  value = oci_events_rule.tf_rule.state
}

# ── Notifications ───────────────────────────────────────────────────────────

resource "oci_ons_notification_topic" "tf_topic" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-topic"
  description    = "terraform compat topic"
}

resource "oci_ons_subscription" "tf_subscription" {
  compartment_id = var.tenancy_ocid
  topic_id       = oci_ons_notification_topic.tf_topic.id
  protocol       = "EMAIL"
  endpoint       = "tf-compat@example.com"
}

output "topic_state" {
  value = oci_ons_notification_topic.tf_topic.state
}

output "subscription_state" {
  value = oci_ons_subscription.tf_subscription.state
}

# ── Monitoring ──────────────────────────────────────────────────────────────

resource "oci_monitoring_alarm" "tf_alarm" {
  compartment_id        = var.tenancy_ocid
  metric_compartment_id = var.tenancy_ocid
  display_name          = "tf-compat-alarm"
  namespace             = "tf_compat"
  query                 = "Latency[1m]{host = \"web-1\"}.max() > 500"
  severity              = "CRITICAL"
  destinations          = [oci_ons_notification_topic.tf_topic.id]
  is_enabled            = true
  pending_duration      = "PT5M"
  body                  = "Latency is above 500 ms"
}

output "alarm_state" {
  value = oci_monitoring_alarm.tf_alarm.state
}

# ── Logging ─────────────────────────────────────────────────────────────────

resource "oci_logging_log_group" "tf_log_group" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-log-group"
  description    = "terraform compat log group"
}

resource "oci_logging_log" "tf_log" {
  log_group_id       = oci_logging_log_group.tf_log_group.id
  display_name       = "tf-compat-log"
  log_type           = "CUSTOM"
  retention_duration = 60
}

output "log_state" {
  value = oci_logging_log.tf_log.state
}

# ── DNS ─────────────────────────────────────────────────────────────────────

resource "oci_dns_zone" "tf_global_zone" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-global.example"
  zone_type      = "PRIMARY"
}

resource "oci_dns_view" "tf_view" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-view"
  scope          = "PRIVATE"
}

resource "oci_dns_zone" "tf_private_zone" {
  compartment_id = var.tenancy_ocid
  name           = "tf-compat-private.example"
  zone_type      = "PRIMARY"
  scope          = "PRIVATE"
  view_id        = oci_dns_view.tf_view.id
}

resource "oci_dns_rrset" "tf_a" {
  zone_name_or_id = oci_dns_zone.tf_global_zone.id
  domain          = "www.tf-compat-global.example"
  rtype           = "A"

  items {
    domain = "www.tf-compat-global.example"
    rtype  = "A"
    rdata  = "192.0.2.10"
    ttl    = 300
  }
}

resource "oci_dns_rrset" "tf_cname" {
  zone_name_or_id = oci_dns_zone.tf_global_zone.id
  domain          = "alias.tf-compat-global.example"
  rtype           = "CNAME"

  items {
    domain = "alias.tf-compat-global.example"
    rtype  = "CNAME"
    rdata  = "www.tf-compat-global.example."
    ttl    = 300
  }
}

resource "oci_dns_rrset" "tf_txt" {
  zone_name_or_id = oci_dns_zone.tf_private_zone.id
  view_id         = oci_dns_view.tf_view.id
  domain          = "app.tf-compat-private.example"
  rtype           = "TXT"

  items {
    domain = "app.tf-compat-private.example"
    rtype  = "TXT"
    rdata  = "hello from terraform"
    ttl    = 60
  }
}

data "oci_core_vcn_dns_resolver_association" "tf_vcn_resolver" {
  vcn_id = oci_core_vcn.tf_vcn.id
}

resource "oci_dns_resolver" "tf_resolver" {
  resolver_id = data.oci_core_vcn_dns_resolver_association.tf_vcn_resolver.dns_resolver_id
  scope       = "PRIVATE"

  attached_views {
    view_id = oci_dns_view.tf_view.id
  }
}

output "dns_resolver_vcn" {
  value = oci_dns_resolver.tf_resolver.attached_vcn_id
}

output "dns_zone_state" {
  value = oci_dns_zone.tf_private_zone.state
}

output "dns_cname_rdata" {
  value = one(oci_dns_rrset.tf_cname.items).rdata
}

# NOTE: oci_functions_application is deliberately NOT exercised here — the provider
# hardcodes a 5-minute post-destroy sleep (ExtraWaitPostDelete) outside httpreplay
# mode, which would dominate the suite's runtime. Functions coverage lives in the
# SDK suites and FunctionsDockerTest instead.

output "queue_messages_endpoint" {
  value = oci_queue_queue.tf_queue.messages_endpoint
}

output "vault_management_endpoint" {
  value = oci_kms_vault.tf_vault.management_endpoint
}

output "key_state" {
  value = oci_kms_key.tf_key.state
}

output "stream_messages_endpoint" {
  value = oci_streaming_stream.tf_stream.messages_endpoint
}

output "stream_pool_state" {
  value = oci_streaming_stream_pool.tf_stream_pool.state
}

output "pool_stream_compartment" {
  value = oci_streaming_stream.tf_pool_stream.compartment_id == var.tenancy_ocid
}

# ── Networking (VCN) ───────────────────────────────────────────────────────

data "oci_core_services" "all" {
  filter {
    name   = "name"
    values = ["All .* Services In Oracle Services Network"]
    regex  = true
  }
}

resource "oci_core_vcn" "tf_vcn" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-vcn"
  cidr_blocks    = ["10.0.0.0/16"]
  dns_label      = "tfcompat"
}

resource "oci_core_internet_gateway" "tf_igw" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-igw"
  enabled        = true
}

resource "oci_core_nat_gateway" "tf_nat" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-nat"
}

resource "oci_core_service_gateway" "tf_sgw" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-sgw"

  services {
    service_id = data.oci_core_services.all.services[0].id
  }
}

resource "oci_core_route_table" "tf_public_rt" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-public-rt"

  route_rules {
    destination       = "0.0.0.0/0"
    destination_type  = "CIDR_BLOCK"
    network_entity_id = oci_core_internet_gateway.tf_igw.id
  }
}

resource "oci_core_route_table" "tf_private_rt" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-private-rt"

  route_rules {
    destination       = "0.0.0.0/0"
    network_entity_id = oci_core_nat_gateway.tf_nat.id
  }

  route_rules {
    destination       = data.oci_core_services.all.services[0].cidr_block
    destination_type  = "SERVICE_CIDR_BLOCK"
    network_entity_id = oci_core_service_gateway.tf_sgw.id
  }
}

# A transit hub: a DRG, the VCN attached to it, and a route to the networks behind it.
resource "oci_core_drg" "tf_drg" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-drg"
}

resource "oci_core_drg_attachment" "tf_drg_attachment" {
  drg_id             = oci_core_drg.tf_drg.id
  drg_route_table_id = oci_core_drg.tf_drg.default_drg_route_tables[0].vcn
  display_name       = "tf-compat-drg-attachment"

  network_details {
    type           = "VCN"
    id             = oci_core_vcn.tf_vcn.id
    vcn_route_type = "VCN_CIDRS"
  }
}

resource "oci_core_route_table" "tf_drg_rt" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-drg-rt"

  route_rules {
    destination       = "192.168.0.0/16"
    network_entity_id = oci_core_drg_attachment.tf_drg_attachment.drg_id
  }
}

data "oci_core_drg_attachments" "tf_drg_attachments" {
  compartment_id = var.tenancy_ocid
  drg_id         = oci_core_drg_attachment.tf_drg_attachment.drg_id
}

output "drg_attachment_state" {
  value = oci_core_drg_attachment.tf_drg_attachment.state
}

output "drg_attachments_listed" {
  value = length(data.oci_core_drg_attachments.tf_drg_attachments.drg_attachments)
}

resource "oci_core_security_list" "tf_sl" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-sl"

  egress_security_rules {
    destination = "0.0.0.0/0"
    protocol    = "all"
  }

  ingress_security_rules {
    source   = "10.0.0.0/16"
    protocol = "6"

    tcp_options {
      min = 5432
      max = 5432
    }
  }
}

resource "oci_core_network_security_group" "tf_nsg" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-nsg"
}

resource "oci_core_network_security_group_security_rule" "tf_nsg_https" {
  network_security_group_id = oci_core_network_security_group.tf_nsg.id
  direction                 = "INGRESS"
  protocol                  = "6"
  source                    = "0.0.0.0/0"
  source_type               = "CIDR_BLOCK"

  tcp_options {
    destination_port_range {
      min = 443
      max = 443
    }
  }
}

resource "oci_core_dhcp_options" "tf_dhcp" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-dhcp"

  options {
    type        = "DomainNameServer"
    server_type = "VcnLocalPlusInternet"
  }
}

resource "oci_core_subnet" "tf_api_subnet" {
  compartment_id    = var.tenancy_ocid
  vcn_id            = oci_core_vcn.tf_vcn.id
  display_name      = "tf-compat-api-subnet"
  cidr_block        = "10.0.0.0/28"
  dns_label         = "api"
  route_table_id    = oci_core_route_table.tf_public_rt.id
  security_list_ids = [oci_core_security_list.tf_sl.id]
  dhcp_options_id   = oci_core_dhcp_options.tf_dhcp.id
}

resource "oci_core_subnet" "tf_lb_subnet" {
  compartment_id = var.tenancy_ocid
  vcn_id         = oci_core_vcn.tf_vcn.id
  display_name   = "tf-compat-lb-subnet"
  cidr_block     = "10.0.1.0/24"
  route_table_id = oci_core_route_table.tf_public_rt.id
}

resource "oci_core_subnet" "tf_private_subnet" {
  compartment_id             = var.tenancy_ocid
  vcn_id                     = oci_core_vcn.tf_vcn.id
  display_name               = "tf-compat-private-subnet"
  cidr_block                 = "10.0.2.0/24"
  route_table_id             = oci_core_route_table.tf_private_rt.id
  prohibit_public_ip_on_vnic = true
}

output "vcn_domain_name" {
  value = oci_core_vcn.tf_vcn.vcn_domain_name
}

output "api_subnet_domain_name" {
  value = oci_core_subnet.tf_api_subnet.subnet_domain_name
}

# ── Load Balancer ───────────────────────────────────────────────────────────

resource "oci_load_balancer_load_balancer" "tf_lb" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-lb"
  shape          = "flexible"
  subnet_ids     = [oci_core_subnet.tf_lb_subnet.id]

  shape_details {
    minimum_bandwidth_in_mbps = 10
    maximum_bandwidth_in_mbps = 100
  }
}

resource "oci_load_balancer_backend_set" "tf_backend_set" {
  load_balancer_id = oci_load_balancer_load_balancer.tf_lb.id
  name             = "tf-compat-web"
  policy           = "ROUND_ROBIN"

  health_checker {
    protocol = "HTTP"
    url_path = "/health"
    port     = 8080
  }
}

resource "oci_load_balancer_backend" "tf_backend" {
  load_balancer_id = oci_load_balancer_load_balancer.tf_lb.id
  backendset_name  = oci_load_balancer_backend_set.tf_backend_set.name
  ip_address       = "10.0.1.10"
  port             = 8080
}

resource "oci_load_balancer_listener" "tf_listener" {
  load_balancer_id         = oci_load_balancer_load_balancer.tf_lb.id
  name                     = "tf-compat-http"
  default_backend_set_name = oci_load_balancer_backend_set.tf_backend_set.name
  port                     = 80
  protocol                 = "HTTP"
  rule_set_names           = [oci_load_balancer_rule_set.tf_rule_set.name]
  routing_policy_name      = oci_load_balancer_load_balancer_routing_policy.tf_routing_policy.name
  path_route_set_name      = oci_load_balancer_path_route_set.tf_path_route_set.name
}

resource "oci_load_balancer_load_balancer_routing_policy" "tf_routing_policy" {
  load_balancer_id           = oci_load_balancer_load_balancer.tf_lb.id
  name                       = "tf_compat_routing_policy"
  condition_language_version = "V1"

  rules {
    name      = "api_rule"
    condition = "any(http.request.url.path sw '/api')"

    actions {
      name             = "FORWARD_TO_BACKENDSET"
      backend_set_name = oci_load_balancer_backend_set.tf_backend_set.name
    }
  }
}

resource "oci_load_balancer_path_route_set" "tf_path_route_set" {
  load_balancer_id = oci_load_balancer_load_balancer.tf_lb.id
  name             = "tf_compat_path_routes"

  path_routes {
    backend_set_name = oci_load_balancer_backend_set.tf_backend_set.name
    path             = "/static"

    path_match_type {
      match_type = "PREFIX_MATCH"
    }
  }
}

resource "oci_load_balancer_rule_set" "tf_rule_set" {
  load_balancer_id = oci_load_balancer_load_balancer.tf_lb.id
  name             = "tf_compat_rules"

  items {
    action        = "REDIRECT"
    response_code = 301
    conditions {
      attribute_name  = "PATH"
      attribute_value = "/"
      operator        = "PREFIX_MATCH"
    }
    redirect_uri {
      protocol = "HTTPS"
      port     = 443
    }
  }
  items {
    action = "ADD_HTTP_RESPONSE_HEADER"
    header = "Strict-Transport-Security"
    value  = "max-age=31536000"
  }
}

output "lb_rule_set_names" {
  value = join(",", oci_load_balancer_listener.tf_listener.rule_set_names)
}

output "lb_routing_policy_name" {
  value = oci_load_balancer_listener.tf_listener.routing_policy_name
}

output "lb_path_route_set_name" {
  value = oci_load_balancer_listener.tf_listener.path_route_set_name
}

output "lb_state" {
  value = oci_load_balancer_load_balancer.tf_lb.state
}

output "lb_backend_name" {
  value = oci_load_balancer_backend.tf_backend.name
}

# ── Network Load Balancer ───────────────────────────────────────────────────

resource "oci_network_load_balancer_network_load_balancer" "tf_nlb" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-nlb"
  subnet_id      = oci_core_subnet.tf_lb_subnet.id
}

resource "oci_network_load_balancer_backend_set" "tf_nlb_backend_set" {
  network_load_balancer_id = oci_network_load_balancer_network_load_balancer.tf_nlb.id
  name                     = "tf-compat-dns"
  policy                   = "TWO_TUPLE"

  health_checker {
    protocol = "TCP"
    port     = 53
  }
}

resource "oci_network_load_balancer_backend" "tf_nlb_backend" {
  network_load_balancer_id = oci_network_load_balancer_network_load_balancer.tf_nlb.id
  backend_set_name         = oci_network_load_balancer_backend_set.tf_nlb_backend_set.name
  ip_address               = "10.0.1.11"
  port                     = 53
}

resource "oci_network_load_balancer_listener" "tf_nlb_listener" {
  network_load_balancer_id = oci_network_load_balancer_network_load_balancer.tf_nlb.id
  name                     = "tf-compat-dns"
  default_backend_set_name = oci_network_load_balancer_backend_set.tf_nlb_backend_set.name
  port                     = 53
  protocol                 = "TCP_AND_UDP"
}

output "nlb_state" {
  value = oci_network_load_balancer_network_load_balancer.tf_nlb.state
}

output "nlb_backend_name" {
  value = oci_network_load_balancer_backend.tf_nlb_backend.name
}

# ── Autonomous Recovery Service ─────────────────────────────────────────────

resource "oci_recovery_recovery_service_subnet" "tf_recovery_subnet" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-recovery-subnet"
  vcn_id         = oci_core_vcn.tf_vcn.id
  subnets        = [oci_core_subnet.tf_private_subnet.id]
  freeform_tags  = { "team" = "dba" }
}

output "recovery_subnet_state" {
  value = oci_recovery_recovery_service_subnet.tf_recovery_subnet.state
}

output "recovery_subnet_first_subnet" {
  value = one(oci_recovery_recovery_service_subnet.tf_recovery_subnet.subnets)
}

output "private_subnet_id" {
  value = oci_core_subnet.tf_private_subnet.id
}

# ── Oracle Integration ──────────────────────────────────────────────────────

resource "oci_integration_integration_instance" "tf_integration" {
  compartment_id            = var.tenancy_ocid
  display_name              = "tf-compat-integration"
  integration_instance_type = "STANDARDX"
  shape                     = "DEVELOPMENT"
  is_byol                   = false
  message_packs             = 1
  domain_id                 = "ocid1.domain.oc1..tfcompat"
  is_file_server_enabled    = true
  freeform_tags             = { "team" = "apps" }

  # Not custom_endpoint: the provider requires its dns_zone_name but never sends it to the API.
  alternate_custom_endpoints {
    hostname = "integration.example.com"
  }

  network_endpoint_details {
    network_endpoint_type = "PUBLIC"
    allowlisted_http_ips  = ["192.0.2.0/24"]

    allowlisted_http_vcns {
      id              = oci_core_vcn.tf_vcn.id
      allowlisted_ips = ["10.0.0.0/16"]
    }
  }
}

data "oci_integration_integration_instances" "tf_integrations" {
  compartment_id = var.tenancy_ocid
  display_name   = oci_integration_integration_instance.tf_integration.display_name
  state          = "ACTIVE"
}

output "integration_state" {
  value = oci_integration_integration_instance.tf_integration.state
}

output "integration_url" {
  value = oci_integration_integration_instance.tf_integration.instance_url
}

output "integration_listed_url" {
  value = one(data.oci_integration_integration_instances.tf_integrations.integration_instances).instance_url
}

# ── Connector Hub ───────────────────────────────────────────────────────────

resource "oci_sch_service_connector" "tf_connector" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-connector"
  source {
    kind      = "streaming"
    stream_id = oci_streaming_stream.tf_stream.id
    cursor {
      kind = "TRIM_HORIZON"
    }
  }
  target {
    kind                      = "objectStorage"
    bucket                    = oci_objectstorage_bucket.tf_bucket.name
    object_name_prefix        = "stream"
    batch_rollover_time_in_ms = 60000
  }
}

output "connector_state" {
  value = oci_sch_service_connector.tf_connector.state
}

# ── Container Registry (OCIR) ───────────────────────────────────────────────

resource "oci_artifacts_container_configuration" "tf_container_configuration" {
  compartment_id                      = var.tenancy_ocid
  is_repository_created_on_first_push = true
}

resource "oci_artifacts_container_repository" "tf_repository" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat/app"
  is_public      = false
  is_immutable   = false

  readme {
    content = "# tf-compat"
    format  = "TEXT_MARKDOWN"
  }
}

output "container_repository_namespace" {
  value = oci_artifacts_container_repository.tf_repository.namespace
}

# ── Container Engine for Kubernetes (OKE) ───────────────────────────────────

# Every optional setting Terraform reads back is set, so the second plan in the bats suite
# shows any of them the emulator fails to return as sent.
resource "oci_containerengine_cluster" "tf_cluster" {
  compartment_id     = var.tenancy_ocid
  name               = "tf-compat-cluster"
  vcn_id             = oci_core_vcn.tf_vcn.id
  kubernetes_version = "v1.30.1"
  type               = "ENHANCED_CLUSTER"

  endpoint_config {
    subnet_id            = oci_core_subnet.tf_api_subnet.id
    is_public_ip_enabled = false
    nsg_ids              = [oci_core_network_security_group.tf_nsg.id]
  }

  cluster_pod_network_options {
    cni_type = "FLANNEL_OVERLAY"
  }

  options {
    service_lb_subnet_ids = [oci_core_subnet.tf_lb_subnet.id]

    kubernetes_network_config {
      pods_cidr     = "10.244.0.0/16"
      services_cidr = "10.96.0.0/16"
    }

    add_ons {
      is_kubernetes_dashboard_enabled = false
      is_tiller_enabled               = false
    }

    admission_controller_options {
      is_pod_security_policy_enabled = false
    }
  }

  image_policy_config {
    is_policy_enabled = false
  }

  freeform_tags = {
    "suite" = "compat"
  }
}

resource "oci_containerengine_node_pool" "tf_node_pool" {
  cluster_id         = oci_containerengine_cluster.tf_cluster.id
  compartment_id     = var.tenancy_ocid
  name               = "tf-compat-nodepool"
  kubernetes_version = "v1.30.1"
  node_shape         = "VM.Standard.E4.Flex"
}

output "cluster_id" {
  value = oci_containerengine_cluster.tf_cluster.id
}

output "cluster_type" {
  value = oci_containerengine_cluster.tf_cluster.type
}

data "oci_tenantmanagercontrolplane_organizations" "orgs" {
  compartment_id = var.tenancy_ocid
}

output "organizations_read" {
  value = length(data.oci_tenantmanagercontrolplane_organizations.orgs.organization_collection)
}

# ── Database with PostgreSQL ────────────────────────────────────────────────

resource "oci_psql_db_system" "tf_db_system" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-db"
  db_version     = "15"
  shape          = "PostgreSQL.VM.Standard.E4.Flex.2.32GB"

  network_details {
    subnet_id = oci_core_subnet.tf_private_subnet.id
  }

  storage_details {
    is_regionally_durable = true
    system_type           = "OCI_OPTIMIZED_STORAGE"
  }

  credentials {
    username = "admin_user"
    password_details {
      password_type = "PLAIN_TEXT"
      password      = "BEstrO0ng_#11"
    }
  }
}

data "oci_psql_db_system_connection_detail" "tf_db_connection" {
  db_system_id = oci_psql_db_system.tf_db_system.id
}

output "db_system_state" {
  value = oci_psql_db_system.tf_db_system.state
}

output "db_system_port" {
  value = data.oci_psql_db_system_connection_detail.tf_db_connection.primary_db_endpoint[0].port
}

output "db_system_ca_certificate" {
  value = data.oci_psql_db_system_connection_detail.tf_db_connection.ca_certificate
}

resource "oci_psql_configuration" "tf_flexible_configuration" {
  compartment_id = var.tenancy_ocid
  display_name   = "tf-compat-flex-configuration"
  db_version     = "15"
  shape          = "VM.Standard.E4.Flex"

  db_configuration_overrides {
    items {
      config_key             = "effective_io_concurrency"
      overriden_config_value = "1"
    }
  }

  instance_memory_size_in_gbs = "0"
  instance_ocpu_count         = "0"
  is_flexible                 = true
}

output "configuration_state" {
  value = oci_psql_configuration.tf_flexible_configuration.state
}

output "configuration_shape" {
  value = oci_psql_configuration.tf_flexible_configuration.shape
}

resource "oci_psql_backup" "tf_db_backup" {
  compartment_id = var.tenancy_ocid
  db_system_id   = oci_psql_db_system.tf_db_system.id
  display_name   = "tf-db-backup"
}

output "backup_state" {
  value = oci_psql_backup.tf_db_backup.state
}

output "backup_source_type" {
  value = oci_psql_backup.tf_db_backup.source_type
}

# NoSQL Database: the provider acceptance test's DDL (identity and UUID columns, a shard key),
# an index on it and the tables data source. Both resources wait on work requests whose
# resource is entityType TABLE.
resource "oci_nosql_table" "tf_table" {
  compartment_id = var.tenancy_ocid
  name           = "tf_compat_table"
  ddl_statement  = "CREATE TABLE IF NOT EXISTS tf_compat_table(id INTEGER GENERATED ALWAYS AS IDENTITY, name STRING, age STRING, info JSON, guid STRING AS UUID, PRIMARY KEY(SHARD(id)))"

  table_limits {
    max_read_units     = 10
    max_write_units    = 10
    max_storage_in_gbs = 1
  }
}

resource "oci_nosql_index" "tf_index" {
  table_name_or_id = oci_nosql_table.tf_table.id
  name             = "tf_compat_name_idx"

  keys {
    column_name = "name"
  }
}

data "oci_nosql_tables" "tf_tables" {
  compartment_id = var.tenancy_ocid
  name           = oci_nosql_table.tf_table.name
}

output "nosql_table_state" {
  value = oci_nosql_table.tf_table.state
}

output "nosql_index_state" {
  value = oci_nosql_index.tf_index.state
}

output "nosql_tables_listed" {
  value = length(data.oci_nosql_tables.tf_tables.table_collection)
}

# ── MySQL HeatWave ──────────────────────────────────────────────────────────

data "oci_identity_availability_domains" "tf_mysql_ads" {
  compartment_id = var.tenancy_ocid
}

data "oci_mysql_shapes" "tf_mysql_shapes" {
  compartment_id = var.tenancy_ocid
  name           = "MySQL.2"
}

data "oci_mysql_mysql_versions" "tf_mysql_versions" {
  compartment_id = var.tenancy_ocid
}

data "oci_mysql_mysql_configurations" "tf_mysql_configurations" {
  compartment_id = var.tenancy_ocid
  shape_name     = "MySQL.2"
  type           = ["DEFAULT"]
  display_name   = "MySQL.2.Standalone"
}

resource "oci_mysql_mysql_db_system" "tf_mysql_db_system" {
  compartment_id          = var.tenancy_ocid
  availability_domain     = data.oci_identity_availability_domains.tf_mysql_ads.availability_domains[0].name
  display_name            = "tf-compat-mysql"
  shape_name              = "MySQL.2"
  subnet_id               = oci_core_subnet.tf_private_subnet.id
  configuration_id        = data.oci_mysql_mysql_configurations.tf_mysql_configurations.configurations[0].id
  mysql_version           = "8.4"
  admin_username          = "admin_user"
  admin_password          = "BEstrO0ng_#11"
  data_storage_size_in_gb = 50

  maintenance {
    window_start_time = "sun 01:00"
  }
}

output "mysql_db_system_state" {
  value = oci_mysql_mysql_db_system.tf_mysql_db_system.state
}

output "mysql_db_system_port" {
  value = oci_mysql_mysql_db_system.tf_mysql_db_system.endpoints[0].port
}

output "mysql_shape_cpu_core_count" {
  value = data.oci_mysql_shapes.tf_mysql_shapes.shapes[0].cpu_core_count
}

output "mysql_version_families" {
  value = length(data.oci_mysql_mysql_versions.tf_mysql_versions.versions)
}

# ── Container Instances ─────────────────────────────────────────────────────

data "oci_identity_availability_domains" "tf_ads" {
  compartment_id = var.tenancy_ocid
}

data "oci_container_instances_container_instance_shapes" "tf_ci_shapes" {
  compartment_id = var.tenancy_ocid
}

resource "oci_container_instances_container_instance" "tf_container_instance" {
  compartment_id      = var.tenancy_ocid
  availability_domain = data.oci_identity_availability_domains.tf_ads.availability_domains[0].name
  display_name        = "tf-compat-container-instance"
  shape               = "CI.Standard.E4.Flex"

  shape_config {
    ocpus         = 1
    memory_in_gbs = 2
  }

  containers {
    display_name          = "tf-compat-web"
    image_url             = "busybox:1.36"
    command               = ["httpd"]
    arguments             = ["-f", "-p", "8080"]
    environment_variables = { MODE = "terraform" }

    volume_mounts {
      mount_path  = "/data"
      volume_name = "scratch"
    }
  }

  vnics {
    subnet_id = oci_core_subnet.tf_private_subnet.id
  }

  volumes {
    name        = "scratch"
    volume_type = "EMPTYDIR"
  }
}

output "container_instance_state" {
  value = oci_container_instances_container_instance.tf_container_instance.state
}

output "container_instance_private_ip" {
  value = oci_container_instances_container_instance.tf_container_instance.vnics[0].private_ip
}

output "container_instance_shape_names" {
  value = join(",", [for shape in data.oci_container_instances_container_instance_shapes.tf_ci_shapes.container_instance_shape_collection[0].items : shape.name])
}

# ── Compute ─────────────────────────────────────────────────────────────────

data "oci_core_images" "tf_images" {
  compartment_id           = var.tenancy_ocid
  operating_system         = "Oracle Linux"
  operating_system_version = "9"
  sort_by                  = "TIMECREATED"
  sort_order               = "DESC"

  # Platform images only: tf_custom_image below is newer and would otherwise come first on the
  # next plan, replacing the instance it was taken from.
  filter {
    name   = "display_name"
    values = ["^Oracle-Linux-"]
    regex  = true
  }
}

data "oci_core_shapes" "tf_shapes" {
  compartment_id = var.tenancy_ocid
}

resource "oci_core_instance" "tf_instance" {
  compartment_id      = var.tenancy_ocid
  availability_domain = data.oci_identity_availability_domains.tf_ads.availability_domains[0].name
  display_name        = "tf-compat-instance"
  shape               = "VM.Standard.E4.Flex"

  shape_config {
    ocpus         = 1
    memory_in_gbs = 2
  }

  source_details {
    source_type = "image"
    source_id   = data.oci_core_images.tf_images.images[0].id
  }

  create_vnic_details {
    subnet_id        = oci_core_subnet.tf_private_subnet.id
    assign_public_ip = false
    hostname_label   = "tfcompat"
  }

  metadata = {
    ssh_authorized_keys = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHf1oCi6xaRyEY4sgbTVdgDkPVYvpOOUW4Ne4QGbVD5l tf-compat"
  }
}

output "instance_state" {
  value = oci_core_instance.tf_instance.state
}

output "instance_private_ip" {
  value = oci_core_instance.tf_instance.private_ip
}

resource "oci_core_vnic_attachment" "tf_secondary_vnic" {
  instance_id  = oci_core_instance.tf_instance.id
  display_name = "tf-compat-secondary-vnic"

  create_vnic_details {
    subnet_id        = oci_core_subnet.tf_private_subnet.id
    assign_public_ip = false
    display_name     = "tf-compat-secondary"
  }
}

output "secondary_vnic_state" {
  value = oci_core_vnic_attachment.tf_secondary_vnic.state
}

resource "oci_core_private_ip" "tf_secondary_ip" {
  vnic_id      = oci_core_vnic_attachment.tf_secondary_vnic.vnic_id
  display_name = "tf-compat-secondary-ip"
}

data "oci_core_private_ips" "tf_instance_private_ips" {
  subnet_id  = oci_core_subnet.tf_private_subnet.id
  ip_address = oci_core_instance.tf_instance.private_ip
}

output "secondary_private_ip_primary" {
  value = oci_core_private_ip.tf_secondary_ip.is_primary
}

output "instance_private_ip_is_primary" {
  value = data.oci_core_private_ips.tf_instance_private_ips.private_ips[0].is_primary
}

output "compute_shape_names" {
  value = join(",", [for shape in data.oci_core_shapes.tf_shapes.shapes : shape.name])
}

resource "oci_core_image" "tf_custom_image" {
  compartment_id = var.tenancy_ocid
  instance_id    = oci_core_instance.tf_instance.id
  display_name   = "tf-compat-image"
}

output "custom_image_state" {
  value = oci_core_image.tf_custom_image.state
}

output "custom_image_base_matches" {
  value = oci_core_image.tf_custom_image.base_image_id == data.oci_core_images.tf_images.images[0].id
}

resource "oci_core_volume" "tf_volume" {
  compartment_id      = var.tenancy_ocid
  availability_domain = data.oci_identity_availability_domains.tf_ads.availability_domains[0].name
  display_name        = "tf-compat-volume"
  size_in_gbs         = 50
}

resource "oci_core_volume_attachment" "tf_volume_attachment" {
  attachment_type = "paravirtualized"
  instance_id     = oci_core_instance.tf_instance.id
  volume_id       = oci_core_volume.tf_volume.id
  display_name    = "tf-compat-volume-attachment"
}

data "oci_core_volume_backup_policies" "tf_backup_policies" {
  filter {
    name   = "display_name"
    values = ["gold"]
  }
}

resource "oci_core_volume_backup_policy_assignment" "tf_backup_policy_assignment" {
  asset_id  = oci_core_volume.tf_volume.id
  policy_id = data.oci_core_volume_backup_policies.tf_backup_policies.volume_backup_policies[0].id
}

output "volume_backup_policy_assigned" {
  value = oci_core_volume_backup_policy_assignment.tf_backup_policy_assignment.asset_id == oci_core_volume.tf_volume.id
}

output "volume_state" {
  value = oci_core_volume.tf_volume.state
}

output "volume_attachment_device" {
  value = oci_core_volume_attachment.tf_volume_attachment.device
}

# ── Autonomous Database ─────────────────────────────────────────────────────

# The compat emulator runs the database service in mock mode (no Autonomous Database Free
# container). The create waits on its work request through the provider's core
# WorkRequestClient, which the suite container answers locally (run-bats-in-container.sh).
resource "oci_database_autonomous_database" "tf_adb" {
  compartment_id           = var.tenancy_ocid
  db_name                  = "tfcompatadb"
  display_name             = "tf-compat-adb"
  admin_password           = "TfCompat_Adb_2026"
  compute_model            = "ECPU"
  compute_count            = 2
  data_storage_size_in_tbs = 1
  db_workload              = "OLTP"
}

resource "oci_database_autonomous_database_wallet" "tf_adb_wallet" {
  autonomous_database_id = oci_database_autonomous_database.tf_adb.id
  password               = "TfWallet_2026"
  base64_encode_content  = true
}

output "adb_state" {
  value = oci_database_autonomous_database.tf_adb.state
}

output "adb_high_connection_string" {
  value = oci_database_autonomous_database.tf_adb.connection_strings[0].high
}

output "adb_wallet_content" {
  value     = oci_database_autonomous_database_wallet.tf_adb_wallet.content
  sensitive = true
}

# ── Base Database ───────────────────────────────────────────────────────────

resource "oci_database_db_system" "tf_db_system" {
  compartment_id          = var.tenancy_ocid
  availability_domain     = data.oci_identity_availability_domains.tf_ads.availability_domains[0].name
  subnet_id               = oci_core_subnet.tf_private_subnet.id
  display_name            = "tf-compat-db-system"
  hostname                = "tfcompatdb"
  shape                   = "VM.BaseDB.x86"
  compute_model           = "ECPU"
  compute_count           = 4
  database_edition        = "ENTERPRISE_EDITION"
  data_storage_size_in_gb = 256
  license_model           = "LICENSE_INCLUDED"
  node_count              = 1
  ssh_public_keys         = ["ssh-rsa AAAAB3NzaC1yc2E= tf-compat"]
  freeform_tags           = { "team" = "dba" }

  db_system_options {
    storage_management = "LVM"
  }

  db_home {
    db_version = data.oci_database_db_versions.tf_db_versions.db_versions[0].version

    database {
      db_name        = "TFDB"
      admin_password = "TfCompat_Db#26"
    }
  }
}

data "oci_database_db_versions" "tf_db_versions" {
  compartment_id     = var.tenancy_ocid
  storage_management = "LVM"

  filter {
    name   = "version"
    values = ["19.0.0.0"]
  }
}

data "oci_database_db_homes" "tf_db_homes" {
  compartment_id = var.tenancy_ocid
  db_system_id   = oci_database_db_system.tf_db_system.id
}

data "oci_database_databases" "tf_databases" {
  compartment_id = var.tenancy_ocid
  db_home_id     = data.oci_database_db_homes.tf_db_homes.db_homes[0].db_home_id
}

data "oci_database_db_nodes" "tf_db_nodes" {
  compartment_id = var.tenancy_ocid
  db_system_id   = oci_database_db_system.tf_db_system.id
}

output "base_db_system_state" {
  value = oci_database_db_system.tf_db_system.state
}

output "base_db_home_version" {
  value = data.oci_database_db_homes.tf_db_homes.db_homes[0].db_version
}

output "base_db_connection_string" {
  value = data.oci_database_databases.tf_databases.databases[0].connection_strings[0].cdb_default
}

output "base_db_node_hostname" {
  value = data.oci_database_db_nodes.tf_db_nodes.db_nodes[0].hostname
}

# The standby gets a DB system of its own, which the destroy of the association terminates.
resource "oci_database_data_guard_association" "tf_data_guard" {
  database_id                      = data.oci_database_databases.tf_databases.databases[0].id
  creation_type                    = "NewDbSystem"
  database_admin_password          = "TfCompat_Db#26"
  protection_mode                  = "MAXIMUM_PERFORMANCE"
  transport_type                   = "ASYNC"
  delete_standby_db_home_on_delete = "true"
  availability_domain              = data.oci_identity_availability_domains.tf_ads.availability_domains[1].name
  subnet_id                        = oci_core_subnet.tf_private_subnet.id
  display_name                     = "tf-compat-db-standby"
  hostname                         = "tfcompatstandby"
  compute_model                    = "ECPU"
}

data "oci_database_data_guard_associations" "tf_data_guards" {
  database_id = oci_database_data_guard_association.tf_data_guard.database_id
}

data "oci_database_database" "tf_standby" {
  database_id = oci_database_data_guard_association.tf_data_guard.peer_database_id
}

output "base_db_data_guard_roles" {
  value = join(",", [
    data.oci_database_data_guard_associations.tf_data_guards.data_guard_associations[0].role,
    data.oci_database_data_guard_associations.tf_data_guards.data_guard_associations[0].peer_role,
  ])
}

output "base_db_standby_name" {
  value = data.oci_database_database.tf_standby.db_name
}

# ── OCI Cache ───────────────────────────────────────────────────────────────

resource "oci_redis_redis_cluster" "tf_redis_cluster" {
  compartment_id     = var.tenancy_ocid
  display_name       = "tf-compat-cache"
  node_count         = 1
  node_memory_in_gbs = 2
  software_version   = "VALKEY_8_1"
  subnet_id          = oci_core_subnet.tf_private_subnet.id
}

output "redis_cluster_state" {
  value = oci_redis_redis_cluster.tf_redis_cluster.state
}

output "redis_cluster_mode" {
  value = oci_redis_redis_cluster.tf_redis_cluster.cluster_mode
}

output "redis_cluster_primary_fqdn" {
  value = oci_redis_redis_cluster.tf_redis_cluster.primary_fqdn
}

# API Gateway: a public gateway on the API subnet and a deployment with a stock response route and
# an HTTP backend route. Both resources wait on work requests whose resource entityType is gateway or
# deployment. No function route: a Functions resource brings the 5-minute destroy wait noted above.
resource "oci_apigateway_gateway" "tf_gateway" {
  compartment_id = var.tenancy_ocid
  endpoint_type  = "PUBLIC"
  subnet_id      = oci_core_subnet.tf_api_subnet.id
  display_name   = "tf-compat-gateway"
}

resource "oci_apigateway_deployment" "tf_deployment" {
  compartment_id = var.tenancy_ocid
  gateway_id     = oci_apigateway_gateway.tf_gateway.id
  path_prefix    = "/tf"
  display_name   = "tf-compat-deployment"

  specification {
    request_policies {
      cors {
        allowed_origins = ["https://app.example"]
        allowed_methods = ["GET"]
      }
    }

    routes {
      path    = "/hello"
      methods = ["GET"]

      backend {
        type   = "STOCK_RESPONSE_BACKEND"
        status = 200
        body   = "hello from terraform"

        headers {
          name  = "Content-Type"
          value = "text/plain"
        }
      }
    }

    routes {
      path    = "/proxy/{rest*}"
      methods = ["GET", "POST"]

      backend {
        type = "HTTP_BACKEND"
        # $${...} keeps the API Gateway context variable away from HCL interpolation.
        url = "http://backend.invalid/$${request.path[rest]}"
      }
    }
  }
}

output "apigateway_gateway_state" {
  value = oci_apigateway_gateway.tf_gateway.state
}

output "apigateway_gateway_hostname" {
  value = oci_apigateway_gateway.tf_gateway.hostname
}

output "apigateway_deployment_endpoint" {
  value = oci_apigateway_deployment.tf_deployment.endpoint
}
