terraform {
  required_version = ">= 1.10, < 2.0"
  required_providers {
    oci = {
      source  = "oracle/oci"
      version = "10.1.0"
    }
  }
}
