import os
import pyperclip
import platform

# --- Main Configuration ---
# This script is designed to be run from your project's root directory.
# So, "." is usually the correct setting.
PROJECT_ROOT = "."

# --- Filtering Configuration ---
# Add directories, files, or extensions you want the script to IGNORE.
# Using sets for faster lookups.
CONFIG = {
    "IGNORED_DIRS": {
        ".git", ".gradle", ".idea", "build", "gradle", "captures",
        "release", "debug", "profile", "__pycache__",
        # Common resource dirs that are not useful for code context
        "drawable", "mipmap", "raw", "values", "anim", "color", "font", "menu"
    },
    "IGNORED_FILES": {
        "local.properties", "gradlew", "gradlew.bat", ".gitignore",
        "google-services.json", "export_for_ai.py" # Ignore the script itself
    },
    # The script will ONLY include files with these extensions.
    "INCLUDED_EXTENSIONS": {
        ".kt", ".java", ".xml", ".gradle", ".kts", ".pro", ".md", ".json"
    }
}
# --- End of Configuration ---

def discover_relevant_files():
    """Walks through the project directory and returns a filtered tree of relevant files."""
    file_tree = {}
    for root, dirs, files in os.walk(PROJECT_ROOT, topdown=True):
        # Modify dirs in-place to prevent `os.walk` from descending into ignored folders
        dirs[:] = [d for d in dirs if d not in CONFIG["IGNORED_DIRS"]]

        relative_root = os.path.relpath(root, PROJECT_ROOT)
        if relative_root == ".":
            relative_root = "" # Use empty string for root folder for cleaner display

        relevant_files = []
        for file in files:
            if file in CONFIG["IGNORED_FILES"]:
                continue
            if os.path.splitext(file)[1] in CONFIG["INCLUDED_EXTENSIONS"]:
                full_path = os.path.join(relative_root, file)
                relevant_files.append(os.path.normpath(full_path))

        if relevant_files:
            # Use the normalized relative root as the key
            dir_key = os.path.normpath(relative_root)
            file_tree[dir_key] = sorted(relevant_files)

    return dict(sorted(file_tree.items()))

def display_menu(file_tree, selected_files):
    """Clears the screen and displays the interactive file selection menu."""
    clear_screen()
    print("--- Interactive Project Exporter for AI ---")
    print("Instructions:")
    print(" - Enter a number to toggle a file (e.g., '5').")
    print(" - Enter a range to toggle files (e.g., '8-12').")
    print(" - Enter 'd' + number to toggle a whole directory (e.g., 'd1').")
    print("-" * 40)

    menu_items = []
    dir_map = {}
    file_idx = 1
    dir_idx = 1

    for dirname, files in file_tree.items():
        # Directory header
        is_dir_fully_selected = all(f in selected_files for f in files)
        dir_status = "[*]" if is_dir_fully_selected else "[ ]"
        print(f"\n{dir_status} d{dir_idx} Directory: {dirname}")
        dir_map[f"d{dir_idx}"] = files
        dir_idx += 1

        # Files in directory
        for file_path in files:
            status = "[X]" if file_path in selected_files else "[ ]"
            print(f"  {status} {file_idx: <3} {os.path.basename(file_path)}")
            menu_items.append(file_path)
            file_idx += 1

    print("-" * 40)
    print(f"Total files selected: {len(selected_files)}")
    print("\nCommands: (c)opy to clipboard | (a)ll | (n)one | (q)uit")
    return menu_items, dir_map

def generate_clipboard_content(selected_files):
    """Reads the content of selected files and formats it for the clipboard."""
    output = []
    output.append("Here are the relevant files for my request:\n")

    for file_path in sorted(list(selected_files)):
        try:
            with open(os.path.join(PROJECT_ROOT, file_path), 'r', encoding='utf-8') as f:
                content = f.read()
            
            output.append(f"--- START OF FILE: {file_path} ---\n")
            output.append(content)
            output.append(f"\n--- END OF FILE: {file_path} ---\n\n")
        except Exception as e:
            output.append(f"--- ERROR READING FILE: {file_path} ---\n")
            output.append(str(e))
            output.append(f"\n--- END OF ERROR ---\n\n")
    
    return "".join(output)

def clear_screen():
    """Clears the terminal screen."""
    command = 'cls' if platform.system() == "Windows" else 'clear'
    os.system(command)

def main():
    """Main function to run the interactive session."""
    if not os.path.exists(os.path.join(PROJECT_ROOT, "build.gradle")):
        print(f"WARNING: Could not find 'build.gradle' in '{os.path.abspath(PROJECT_ROOT)}'.")
        print("Please make sure you are running this script from your Android project's root directory.")
        if input("Continue anyway? (y/n): ").lower() != 'y':
            return
            
    file_tree = discover_relevant_files()
    all_files = [file for files in file_tree.values() for file in files]
    selected_files = set()

    while True:
        menu_items, dir_map = display_menu(file_tree, selected_files)
        choice = input("Enter command or number(s): ").lower().strip()

        if choice == 'q':
            break
        elif choice == 'c':
            if not selected_files:
                print("No files selected. Nothing to copy.")
                input("Press Enter to continue...")
                continue
            
            content = generate_clipboard_content(selected_files)
            try:
                pyperclip.copy(content)
                clear_screen()
                print("✅ Success! Project context copied to clipboard.")
                print(f"   - {len(selected_files)} files included.")
                print(f"   - Total size: {len(content) / 1024:.2f} KB")
                break
            except pyperclip.PyperclipException as e:
                print(f"❌ Error: Could not copy to clipboard. {e}")
                input("Press Enter to continue...")
            
        elif choice == 'a':
            selected_files = set(all_files)
        elif choice == 'n':
            selected_files.clear()
        else:
            try:
                # Handle directory selections (e.g., "d1")
                if choice in dir_map:
                    dir_files = dir_map[choice]
                    # If any file from the dir is not selected, select them all.
                    # Otherwise, deselect them all.
                    if any(f not in selected_files for f in dir_files):
                        selected_files.update(dir_files)
                    else:
                        selected_files.difference_update(dir_files)
                    continue

                # Handle range selections (e.g., "5-10")
                if '-' in choice:
                    start, end = map(int, choice.split('-'))
                    for i in range(start, end + 1):
                        if 1 <= i <= len(menu_items):
                            file_path = menu_items[i - 1]
                            if file_path in selected_files:
                                selected_files.remove(file_path)
                            else:
                                selected_files.add(file_path)
                # Handle single number selections
                else:
                    num = int(choice)
                    if 1 <= num <= len(menu_items):
                        file_path = menu_items[num - 1]
                        if file_path in selected_files:
                            selected_files.remove(file_path)
                        else:
                            selected_files.add(file_path)
            except (ValueError, IndexError):
                print(f"Invalid input: '{choice}'. Please try again.")
                input("Press Enter to continue...")


if __name__ == "__main__":
    main()