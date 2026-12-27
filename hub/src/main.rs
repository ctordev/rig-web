//! rig-web hub entry point: parse the environment (fail-fast, every error
//! names the variable) and start the TLS listener. All the logic lives in
//! the library (src/lib.rs) so the tests can run it in-process.

#[tokio::main]
async fn main() {
    let config = match rig_web_hub::Config::from_env() {
        Ok(config) => config,
        Err(e) => {
            eprintln!("FAIL: {e}");
            std::process::exit(1);
        }
    };
    if let Err(e) = rig_web_hub::run(config).await {
        eprintln!("FAIL: {e}");
        std::process::exit(1);
    }
}
