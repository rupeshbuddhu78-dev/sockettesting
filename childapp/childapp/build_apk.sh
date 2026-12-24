#!/bin/bash

# APK Build Script for ChildApp v54
# This script helps you build the signed release APK

echo "=========================================="
echo "ChildApp v54 - APK Build Script"
echo "=========================================="
echo ""

# Check if we're in the right directory
if [ ! -f "gradlew" ]; then
    echo "ERROR: gradlew not found!"
    echo "Please run this script from the project root directory:"
    echo "  cd /path/to/childapp/childapp/childapp"
    exit 1
fi

# Check if local.properties exists
if [ ! -f "local.properties" ]; then
    echo "WARNING: local.properties not found!"
    echo ""
    echo "Creating local.properties from template..."
    cp local.properties.example local.properties
    echo ""
    echo "IMPORTANT: Edit local.properties and add your keystore passwords!"
    echo "File: $(pwd)/local.properties"
    echo ""
    read -p "Press Enter after you've updated local.properties with your keystore details..."
fi

# Make gradlew executable
chmod +x gradlew

echo ""
echo "Building options:"
echo "1. Build Release APK (signed)"
echo "2. Build Debug APK (for testing)"
echo "3. Clean build"
echo "4. Exit"
echo ""

read -p "Choose option (1-4): " choice

case $choice in
    1)
        echo ""
        echo "Building Release APK..."
        echo ""
        ./gradlew clean assembleRelease
        
        if [ $? -eq 0 ]; then
            echo ""
            echo "=========================================="
            echo "BUILD SUCCESSFUL!"
            echo "=========================================="
            echo ""
            echo "APK Location:"
            echo "  app/build/outputs/apk/release/app-release.apk"
            echo ""
            echo "To install on device:"
            echo "  adb install app/build/outputs/apk/release/app-release.apk"
            echo ""
        else
            echo ""
            echo "BUILD FAILED!"
            echo "Check the error messages above."
            echo ""
            echo "Common issues:"
            echo "  - Keystore password incorrect in local.properties"
            echo "  - Android SDK not installed"
            echo "  - Missing dependencies"
            echo ""
        fi
        ;;
    2)
        echo ""
        echo "Building Debug APK..."
        echo ""
        ./gradlew clean assembleDebug
        
        if [ $? -eq 0 ]; then
            echo ""
            echo "=========================================="
            echo "BUILD SUCCESSFUL!"
            echo "=========================================="
            echo ""
            echo "APK Location:"
            echo "  app/build/outputs/apk/debug/app-debug.apk"
            echo ""
            echo "To install on device:"
            echo "  adb install app/build/outputs/apk/debug/app-debug.apk"
            echo ""
        else
            echo ""
            echo "BUILD FAILED!"
            echo ""
        fi
        ;;
    3)
        echo ""
        echo "Cleaning build..."
        ./gradlew clean
        echo "Clean complete!"
        ;;
    4)
        echo "Exiting..."
        exit 0
        ;;
    *)
        echo "Invalid option!"
        exit 1
        ;;
esac
