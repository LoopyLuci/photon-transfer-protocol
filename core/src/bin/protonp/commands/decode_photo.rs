use anyhow::{anyhow, Context, Result};
use std::fs;

use photonp_core::cgg::Geometry;
use photonp_core::cli::DecodePhotoArgs;
use photonp_core::ml::classifier::SymbolClassifier;
use photonp_core::scan;

/// Temperature the app gives the M5 classifier (`PhotonpConstants.MODEL_TEMPERATURE`).
const MODEL_TEMPERATURE: f32 = 0.925;

/// Reads a photograph of a CGG tile, with the classifier first when `--models` is given.
pub fn run(args: DecodePhotoArgs) -> Result<()> {
    let photo = image::open(&args.input)
        .with_context(|| format!("reading {}", args.input.display()))?
        .to_rgb8();
    println!("photo {}x{}", photo.width(), photo.height());
    if args.explain {
        println!("{}", scan::explain(&photo, Geometry::DEFAULT));
    }
    if let Some(path) = &args.resampled {
        match scan::resampled_tile(&photo, Geometry::DEFAULT, 0) {
            Some(tile) => {
                tile.save(path)
                    .with_context(|| format!("writing {}", path.display()))?;
                println!("resampled tile written to {}", path.display());
            }
            None => println!("no tile registered, so nothing was resampled"),
        }
    }

    let classifier = match &args.models {
        Some(dir) => {
            let path = dir.join("m05_classifier_f32.bin");
            let weights =
                fs::read(&path).with_context(|| format!("reading {}", path.display()))?;
            let classifier = SymbolClassifier::new(&weights, 64, MODEL_TEMPERATURE)
                .map_err(|error| anyhow!("loading {}: {error}", path.display()))?;
            Some(classifier)
        }
        None => None,
    };

    let (data, reader) = scan::decode_photo_primary(&photo, Geometry::DEFAULT, classifier.as_ref())
        .map_err(|error| anyhow!("not read: {error}"))?;
    println!("read {} bytes with the {reader:?} reader", data.len());
    if let Some(output) = &args.output {
        fs::write(output, &data).with_context(|| format!("writing {}", output.display()))?;
    }
    Ok(())
}
