
import { useState } from 'react';
import Navigation from './components/Navigation';
import Home from './pages/Home';
import Workspace from './pages/Workspace';
import RequirementConfirmation from './pages/RequirementConfirmation';
import StoryCreation from './pages/StoryCreation';
import AssetExtraction from './pages/AssetExtraction';
import Storyboard from './pages/Storyboard';
import VideoGeneration from './pages/VideoGeneration';
import AssetLibrary from './pages/AssetLibrary';

function App() {
  const [currentPage, setCurrentPage] = useState('home');
  const [currentProject, setCurrentProject] = useState(null);

  const handleNavigate = (page) => {
    setCurrentPage(page);
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  const handleSelectProject = (project) => {
    setCurrentProject(project);
  };

  const handleSaveProject = (updatedProject) => {
    setCurrentProject(updatedProject);
  };

  const renderPage = () => {
    switch (currentPage) {
      case 'home':
        return <Home onNavigate={handleNavigate} />;
      case 'workspace':
        return (
          <Workspace
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'requirement':
        return (
          <RequirementConfirmation
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'story':
        return (
          <StoryCreation 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'asset':
        return (
          <AssetExtraction 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'storyboard':
        return (
          <Storyboard 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'video':
        return (
          <VideoGeneration
            currentProject={currentProject}
            onNavigate={handleNavigate}
          />
        );
      case 'asset-library':
        return (
          <AssetLibrary
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      default:
        return <Home onNavigate={handleNavigate} />;
    }
  };

  return (
    <div className="min-h-screen bg-bg-page">
      <Navigation currentPage={currentPage} onNavigate={handleNavigate} />
      <main className="min-h-screen">
        {renderPage()}
      </main>
    </div>
  );
}

export default App;
