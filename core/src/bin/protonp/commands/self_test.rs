use anyhow::{bail, Result};

/// Runs the built-in encode/decode check and reports the result.
pub fn run() -> Result<()> {
    if protonp_core::self_test() {
        println!("self-test passed");
        Ok(())
    } else {
        bail!("self-test failed")
    }
}
